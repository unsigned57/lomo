//! TUI rendering budgets and repository I/O under large workloads.
//! Repeated timing samples limit scheduler noise. The I/O tests observe file reads.

#[cfg(test)]
pub mod support;

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "Adversarial fixtures must be constructed successfully before probing"
)]
mod tests {
    use super::support::{RuntimeFixture, memo, model_with_memos};
    use lomo_core::{
        OperationId, PlatformAction, PlatformActionBatch, PlatformActionExecutor,
        PlatformBatchResult, RelativeWorkspacePath,
    };
    use lomo_tui::{
        effects::Effect,
        event::Command,
        graphics,
        model::{CancelToken, InputMode, Picker, PickerKind, StatsView, View},
        navigation,
        update::apply_command,
    };
    use ratatui::{Terminal, backend::TestBackend, buffer::Buffer, layout::Rect};
    use ratatui_image::{Resize, ResizeEncodeRender};
    use std::time::{Duration, Instant};

    const FRAME_BUDGET: Duration = Duration::from_millis(16);

    const SAMPLES: usize = 9;

    fn median(mut samples: Vec<Duration>) -> Duration {
        samples.sort_unstable();
        samples
            .get(samples.len() / 2)
            .copied()
            .expect("callers push exactly SAMPLES entries")
    }

    struct ReadLog {
        inner: std::sync::Arc<dyn PlatformActionExecutor>,
        paths: std::sync::Mutex<Vec<String>>,
    }

    impl ReadLog {
        fn wrap(inner: std::sync::Arc<dyn PlatformActionExecutor>) -> Self {
            Self {
                inner,
                paths: std::sync::Mutex::default(),
            }
        }

        fn take(&self) -> Vec<String> {
            std::mem::take(&mut *self.paths.lock().expect("read paths"))
        }
    }

    impl PlatformActionExecutor for ReadLog {
        fn execute(
            &self,
            batch: &PlatformActionBatch,
        ) -> Result<PlatformBatchResult, lomo_core::LomoError> {
            for action in batch.actions() {
                if let PlatformAction::Read { path, .. }
                | PlatformAction::ReadToExchange { path, .. } = action
                {
                    self.paths
                        .lock()
                        .expect("read paths")
                        .push(path.as_str().to_owned());
                }
            }
            self.inner.execute(batch)
        }
    }

    fn draw_feed_frame(model: &lomo_tui::model::AppModel, width: u16, height: u16) -> Duration {
        let mut terminal = Terminal::new(TestBackend::new(width, height)).expect("backend");
        let start = Instant::now();
        terminal
            .draw(|frame| lomo_tui::ui::draw(frame, model))
            .expect("draw");
        start.elapsed()
    }

    #[test]
    fn a_feed_window_stays_bounded_with_thousands_of_memos() {
        for count in [200_usize, 2_000, 8_000] {
            let model = model_with_memos(count, 120, 30).expect("fixture");
            let feed = super::support::feed(&model).expect("feed");
            let start = Instant::now();
            let rows = lomo_tui::feed_layout::feed_window(feed, 94, model.height).rows;
            let pass = start.elapsed();
            assert!(
                rows.len() <= usize::from(model.height) * 8,
                "the feed materializes {} rows in {pass:?} for {count} loaded memos \
                 on a {}-row viewport; a windowed layout must not touch cards \
                 outside the viewport",
                rows.len(),
                model.height
            );
        }
    }

    #[test]
    fn moving_one_card_fits_a_frame_with_eight_thousand_memos() {
        let count = 8_000_usize;
        let mut model = model_with_memos(count, 120, 30).expect("fixture");
        let mut totals = Vec::with_capacity(SAMPLES);
        let mut breakdown = Vec::with_capacity(SAMPLES);
        for _ in 0..SAMPLES {
            let start = Instant::now();
            let effect = apply_command(&mut model, Command::Move(1));
            let apply = start.elapsed();
            let start = Instant::now();
            let hydrate = navigation::hydrate_visible(&mut model);
            let hydrate_t = start.elapsed();
            let draw = draw_feed_frame(&model, 120, 30);
            assert!(effect.is_none(), "one step inside the window must not page");
            assert!(
                hydrate.is_none(),
                "bodies are already resident in the fixture"
            );
            totals.push(apply + hydrate_t + draw);
            breakdown.push((apply, hydrate_t, draw));
        }
        assert_eq!(model.selected_id(), Some("memo-9"));
        let elapsed = median(totals.clone());
        assert!(
            elapsed < FRAME_BUDGET,
            "a single j keypress must fit a frame budget at {count} loaded memos; \
             median {elapsed:?} of {totals:?} \
             (per-sample apply/hydrate/draw: {breakdown:?})"
        );
    }

    #[test]
    fn revisiting_recent_cards_does_not_fetch_unchanged_bodies_again() {
        let mut model = model_with_memos(400, 120, 30).expect("fixture");
        let mut requests: std::collections::BTreeMap<String, u32> =
            std::collections::BTreeMap::new();
        let shared_body = std::sync::Arc::new(
            lomo_tui::content::MemoBody::parse("hydrated body".to_owned()).expect("body"),
        );
        // Drill far past the resident window, then return, delivering each
        // reply like the host does: the memos the user first saw are
        // re-requested from SQLite and re-parsed from Markdown on every revisit.
        for delta in [150_i32, 150, -150, -150, 150, -150] {
            let _effect = apply_command(&mut model, Command::Move(delta));
            while let Some(Effect::Bodies { versions, req }) =
                navigation::hydrate_visible(&mut model)
            {
                let bodies = versions
                    .iter()
                    .map(|version| lomo_tui::effects::BodyReply {
                        version: version.clone(),
                        result: Ok(lomo_tui::effects::LoadedBody {
                            body: std::sync::Arc::clone(&shared_body),
                            attachments: Vec::new(),
                        }),
                    })
                    .collect::<Vec<_>>();
                for version in versions {
                    *requests.entry(version.id.as_str().to_owned()).or_default() += 1;
                }
                let _effect = lomo_tui::messages::apply_message(
                    &mut model,
                    lomo_tui::effects::RuntimeMessage::Bodies { req, bodies },
                );
            }
        }
        let reloaded: Vec<_> = requests.iter().filter(|(_, count)| **count > 1).collect();
        assert!(
            reloaded.is_empty(),
            "the same memo body must not be re-parsed on every scroll revisit; \
             {} distinct memos requested, {} requested more than once (each \
             request = one SQLite fetch + one Markdown parse); re-requested \
             ids: {:?}",
            requests.len(),
            reloaded.len(),
            reloaded.iter().take(5).collect::<Vec<_>>()
        );
    }

    /// Once the resident bound is exceeded, demotion parks the parse in the
    /// version-keyed `BodyCache`: walking back over those cards restores them
    /// with no fetch at all, while a card whose fingerprint moved on misses
    /// its parked entry and re-requests under its new version.
    #[test]
    fn parked_bodies_restore_only_for_the_exact_version() {
        let mut model = model_with_memos(900, 120, 30).expect("fixture");
        let shared_body = std::sync::Arc::new(
            lomo_tui::content::MemoBody::parse("hydrated body".to_owned()).expect("body"),
        );
        let mut requests: std::collections::BTreeMap<String, u32> =
            std::collections::BTreeMap::new();
        let drain = |model: &mut lomo_tui::model::AppModel,
                     requests: &mut std::collections::BTreeMap<String, u32>| {
            while let Some(Effect::Bodies { versions, req }) = navigation::hydrate_visible(model) {
                let bodies = versions
                    .iter()
                    .map(|version| lomo_tui::effects::BodyReply {
                        version: version.clone(),
                        result: Ok(lomo_tui::effects::LoadedBody {
                            body: std::sync::Arc::clone(&shared_body),
                            attachments: Vec::new(),
                        }),
                    })
                    .collect::<Vec<_>>();
                for version in versions {
                    *requests.entry(version.id.as_str().to_owned()).or_default() += 1;
                }
                let _effect = lomo_tui::messages::apply_message(
                    model,
                    lomo_tui::effects::RuntimeMessage::Bodies { req, bodies },
                );
            }
        };
        // Walk past the 512-resident bound to the end of the feed: eviction
        // parks the cards farthest from the anchor, so the tail is parked
        // first and every card the window re-enters on the way down restores
        // from the cache — a fetch anywhere in this walk means a miss.
        for _ in 0..80 {
            let _effect = apply_command(&mut model, Command::Move(12));
            drain(&mut model, &mut requests);
        }
        assert!(
            requests.is_empty(),
            "parked bodies must restore from the versioned cache without a \
             fetch; {} ids were requested: {:?}",
            requests.len(),
            requests.keys().take(5).collect::<Vec<_>>()
        );

        // The parked entry answers only its exact `(id, revision,
        // fingerprint)`: a parked card whose fingerprint moved on — the
        // refresh/edit case — must fetch the new version instead of serving
        // the stale parse.
        let (index, changed) = {
            let View::Feed(feed) = &mut model.view else {
                panic!("feed");
            };
            let (index, memo) = feed
                .memos
                .iter_mut()
                .enumerate()
                .find(|(_, memo)| matches!(memo.body, lomo_tui::model::BodyState::Pending))
                .expect("a parked card left Pending");
            memo.fingerprint = "version-2".to_owned();
            (index, memo.id.as_str().to_owned())
        };
        let selected = {
            let View::Feed(feed) = &model.view else {
                panic!("feed");
            };
            feed.memos
                .iter()
                .position(|memo| Some(&memo.id) == feed.selected.as_ref())
                .expect("selected card")
        };
        let delta = i32::try_from(index).expect("card index")
            - i32::try_from(selected).expect("card index");
        let _effect = apply_command(&mut model, Command::Move(delta));
        drain(&mut model, &mut requests);
        assert_eq!(
            requests.get(changed.as_str()).copied(),
            Some(1),
            "{changed} changed its fingerprint — the parked parse must not \
             answer for the new version"
        );
    }

    #[test]
    fn a_long_note_exposes_only_a_bounded_reader_window() {
        let body = (0..4_000)
            .map(|line| format!("line {line} 内容 wrapping benchmark"))
            .collect::<Vec<_>>()
            .join("\n");
        let mut card = memo("memo-reader", &body).expect("fixture");
        card.summary = body;
        let mut model = model_with_memos(1, 120, 40).expect("fixture");
        model.view = View::Reader {
            memo: card,
            anchor: lomo_tui::model::TextAnchor::default(),
        };
        let start = Instant::now();
        let page = lomo_tui::reader::page(&model).expect("reader page");
        let elapsed = start.elapsed();
        assert!(
            page.rows.len() <= usize::from(model.height) * 8,
            "reader must wrap only the visible window; it wrapped {} rows in \
             {elapsed:?} for a 4000-line body",
            page.rows.len()
        );
    }

    #[test]
    fn fuzzy_search_continues_without_a_repeat_of_the_initial_scan() {
        let fixture = RuntimeFixture::new().expect("fixture");
        fixture.seed(600).expect("seeded workspace");
        let request = |cursor| lomo_application::SearchRequest {
            query_epoch: 1,
            mode: lomo_application::SearchMode::Fuzzy,
            text: "needle".to_owned(),
            filters: lomo_application::MemoFilters::default(),
            sort: lomo_application::MemoSort::default(),
            cursor,
            anchor: None,
            backward: false,
            page_size: lomo_core::PageSize::new(48).expect("page size"),
        };
        let start = Instant::now();
        let first = fixture
            .runtime
            .session
            .search(&request(None))
            .expect("page 1");
        let first_t = start.elapsed();
        let lomo_application::SearchOutcome::Ready(page1) = first else {
            panic!("fuzzy search must be ready");
        };
        let start = Instant::now();
        let second = fixture
            .runtime
            .session
            .search(&request(page1.next_cursor))
            .expect("page 2");
        let second_t = start.elapsed();
        let lomo_application::SearchOutcome::Ready(page2) = second else {
            panic!("fuzzy page 2 must be ready");
        };
        assert_eq!(page1.total, 600);
        assert_eq!(page2.items_before, 48);
        assert_eq!(page2.items.len(), 48);
        let distinct: std::collections::BTreeSet<_> = page1
            .items
            .iter()
            .chain(&page2.items)
            .map(|hit| &hit.memo_id)
            .collect();
        assert_eq!(
            distinct.len(),
            96,
            "both pages must contain different notes"
        );
        assert!(
            second_t < first_t / 4,
            "a cursor page must resume, not rescan; 600 memos: page1={first_t:?} \
             page2={second_t:?} items={}+{} proves every page re-scans and \
             re-scores the whole library",
            page1.items.len(),
            page2.items.len()
        );
    }

    #[test]
    fn attachment_queries_stay_responsive_after_edits() {
        let fixture = RuntimeFixture::new().expect("fixture");
        fixture.seed(400).expect("seeded workspace");
        let mut samples = Vec::with_capacity(SAMPLES);
        let mut last_count = 0_usize;
        for round in 0..SAMPLES {
            fixture
                .runtime
                .session
                .create_memo(lomo_application::CreateMemoRequest {
                    operation_id: OperationId::parse(&format!("op-attach-{round}"))
                        .expect("operation id"),
                    relative_path: Some(
                        RelativeWorkspacePath::parse("2026_09_12.md").expect("path"),
                    ),
                    time_token: Some("11:00:00".to_owned()),
                    content: format!("attachment sample bump {round}"),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: Vec::new(),
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                })
                .expect("commit bump");
            let start = Instant::now();
            let observations = fixture
                .runtime
                .session
                .observe_attachments()
                .expect("attachment index");
            samples.push(start.elapsed());
            last_count = observations.len();
        }
        let elapsed = median(samples.clone());
        assert!(
            elapsed < Duration::from_millis(20),
            "opening the attachments screen must not re-parse the history window; \
             median {elapsed:?} of {samples:?} for {last_count} observations \
             (worker thread: every query/paint queues behind it)"
        );
    }

    #[test]
    fn a_media_change_does_not_read_unchanged_notes() {
        let (_root, config, executor, workspace) = {
            let fixture = RuntimeFixture::new().expect("fixture");
            fixture.seed(300).expect("seeded workspace");
            (
                fixture.root,
                fixture.runtime.session_config.clone(),
                std::sync::Arc::clone(&fixture.runtime.executor),
                fixture.runtime.workspace.clone(),
            )
        };
        let tally = std::sync::Arc::new(ReadLog::wrap(executor));
        let counted: std::sync::Arc<dyn PlatformActionExecutor> =
            std::sync::Arc::<ReadLog>::clone(&tally);
        let session = lomo_application::WorkspaceSession::open(config, counted).expect("warm open");
        let media = workspace.join("media");
        std::fs::create_dir_all(&media).expect("media dir");
        let blob = media.join("big.bin");
        let mut samples = Vec::with_capacity(SAMPLES);
        for round in 0..SAMPLES {
            if round % 2 == 0 {
                std::fs::write(&blob, vec![7u8; 16 * 1024 * 1024]).expect("blob");
            } else {
                std::fs::remove_file(&blob).expect("remove blob");
            }
            drop(tally.take());
            let start = Instant::now();
            let changed = session.rebuild_projection().expect("reconcile");
            samples.push(start.elapsed());
            let paths = tally.take();
            assert!(
                !changed.rewritten,
                "a binary-file delta must not rewrite memo documents"
            );
            assert!(
                paths
                    .iter()
                    .all(|path| path.starts_with(".lomo/") || path == "media/big.bin")
                    && paths
                        .iter()
                        .filter(|path| path.starts_with(".lomo/"))
                        .count()
                        <= 4
                    && paths
                        .iter()
                        .filter(|path| path.as_str() == "media/big.bin")
                        .count()
                        <= 1,
                "reconcile must not re-read unchanged workspace content: round {round}, \
                 read paths {paths:?}, elapsed samples {samples:?}"
            );
        }
    }

    #[test]
    fn a_warm_reopen_reads_only_bounded_internal_metadata() {
        let root = tempfile::tempdir().expect("tempdir");
        // The cold open materializes the projection AND the `.lomo` record
        // cohort for 1500 memos; the warm re-open must not re-read any of them.
        let (config, executor) = {
            use std::fmt::Write;
            let mut text = String::new();
            for index in 0..1_500 {
                write!(
                    text,
                    "- 10:{:02}:{:02}\nbody {index}\n\n",
                    index / 60,
                    index % 60
                )
                .expect("seed write");
            }
            let cold = super::support::runtime_at(root.path(), "notes").expect("cold open");
            std::fs::write(cold.workspace.join("2026_09_11.md"), text).expect("seed file");
            cold.session.rebuild_projection().expect("cold rebuild");
            (
                cold.session_config.clone(),
                std::sync::Arc::clone(&cold.executor),
            )
        };
        for _ in 0..3 {
            let reads = std::sync::Arc::new(ReadLog::wrap(std::sync::Arc::clone(&executor)));
            let counted: std::sync::Arc<dyn PlatformActionExecutor> =
                std::sync::Arc::<ReadLog>::clone(&reads);
            let reopened = lomo_application::WorkspaceSession::open(config.clone(), counted)
                .expect("warm open");
            drop(reopened);
            let paths = reads.take();
            assert!(
                paths.len() <= 4 && paths.iter().all(|path| path.starts_with(".lomo/")),
                "reopening 1500 indexed memos read unexpected files: {paths:?}"
            );
        }
    }

    /// Protocol encode is O(pixels) work — it must live in `prepare_image` on a
    /// worker lane, so a draw-path render only writes the prepared cells and
    /// never re-encodes (B-06/D-07). The structural lock: after prepare, the
    /// stateful protocol reports no resize needed, and a buffer render lands
    /// the payload as one cell write inside a fraction of the frame budget.
    #[test]
    fn draw_path_renders_prepared_cells_without_reencoding() {
        let width = 624_u32; // 78 columns × 8px cells
        let height = 320_u32; // 20 rows × 16px cells
        let mut rgba = Vec::with_capacity((width * height * 4) as usize);
        for index in 0..(width * height) {
            rgba.extend_from_slice(&[
                u8::try_from(index % 256).expect("channel in byte range"),
                u8::try_from((index / 7) % 256).expect("channel in byte range"),
                u8::try_from((index / 31) % 256).expect("channel in byte range"),
                255,
            ]);
        }
        let png = lomo_tui::media::rgba_to_png(width, height, &rgba).expect("png");
        let mut picker = crate::support::picker_with_font_size((8, 16));
        picker.set_protocol_type(ratatui_image::picker::ProtocolType::Sixel);
        let image = graphics::prepare_image(&png, 78, 20, &picker, &CancelToken::live())
            .expect("sixel encode");
        let mut protocol = image.lock_protocol();
        assert!(
            protocol
                .needs_resize(&Resize::Fit(None), image.area().into())
                .is_none(),
            "a prepared image must not re-encode when the draw path renders it"
        );
        let mut buffer = Buffer::empty(Rect::new(0, 0, 80, 24));
        let mut samples = Vec::with_capacity(SAMPLES);
        for _ in 0..SAMPLES {
            let start = Instant::now();
            ratatui::widgets::StatefulWidget::render(
                ratatui_image::StatefulImage::<ratatui_image::protocol::StatefulProtocol>::default(
                ),
                image.area(),
                &mut buffer,
                &mut protocol,
            );
            samples.push(start.elapsed());
        }
        let elapsed = median(samples.clone());
        drop(protocol);
        let symbol = buffer
            .cell((0, 0))
            .expect("payload cell")
            .symbol()
            .to_owned();
        assert!(
            elapsed < FRAME_BUDGET
                && crate::support::has_sixel_dcs(&symbol)
                && symbol.ends_with("\x1b\\"),
            "the draw path writes the prepared sixel payload as one cell write, \
             not a per-pixel encode: {} bytes, median {elapsed:?} of {samples:?}",
            symbol.len()
        );
    }

    #[test]
    fn a_year_of_statistics_draws_within_a_quarter_frame() {
        let stats = StatsView {
            zone: "Asia/Shanghai".to_owned(),
            as_of_year: 2026,
            as_of_month: 9,
            as_of_day: 11,
            total_memos: 5_000,
            total_words: 120_000,
            active_days: 800,
            current_streak: 12,
            longest_streak: 40,
            this_week: 9,
            this_month: 30,
            this_year: 900,
            daily: (1..=28)
                .map(|day| lomo_tui::model::HeatPoint {
                    year: 2026,
                    month: 9,
                    day,
                    count: u64::from(day % 5),
                })
                .collect(),
        };
        let mut terminal = Terminal::new(TestBackend::new(120, 40)).expect("backend");
        let s = lomo_tui::i18n::UiStrings::detect();
        // Measurement hygiene: a single sample picks up parallel-suite load
        // plus ratatui's debug-build `Terminal::draw` overhead (~0.9 ms). The
        // probe measures the heatmap's own arithmetic, so the median of a
        // handful of draws is the honest figure; the budget is unchanged.
        let mut samples = Vec::with_capacity(SAMPLES);
        for _ in 0..SAMPLES {
            let start = Instant::now();
            terminal
                .draw(|frame| {
                    lomo_tui::stats_draw::draw_stats(frame, Rect::new(0, 0, 120, 40), &stats, s);
                })
                .expect("draw");
            samples.push(start.elapsed());
        }
        let elapsed = median(samples.clone());
        assert!(
            elapsed < FRAME_BUDGET / 4,
            "a stats frame must not spend multiple ms on per-day timezone math \
             (~54 visible weeks): median {elapsed:?} of {samples:?}"
        );
    }

    #[test]
    fn a_large_tag_picker_stays_responsive_and_tracks_dictionary_changes() {
        let mut model = model_with_memos(1, 120, 30).expect("fixture");
        model.set_tags(
            (0..600)
                .map(|index| format!("area{index}/topic{index}/sub{index}"))
                .collect(),
        );
        model.input = InputMode::Picker(Picker {
            kind: PickerKind::Tags(lomo_application::TagSelectionMode::Exact),
            text: lomo_tui::input::TextBuffer::default(),
            selected: 0,
            identity: None,
        });
        let InputMode::Picker(picker) = &model.input else {
            panic!("picker");
        };
        let rows = lomo_tui::menu::rows(&model, picker);
        assert_eq!(
            rows.len(),
            1802,
            "two controls and 600 three-level tag paths"
        );
        let mut lookups = Vec::with_capacity(SAMPLES);
        let mut draws = Vec::with_capacity(SAMPLES);
        for _ in 0..SAMPLES {
            let start = Instant::now();
            let current = lomo_tui::menu::rows(&model, picker);
            lookups.push(start.elapsed());
            assert_eq!(current.len(), rows.len());
            draws.push(draw_feed_frame(&model, 120, 30));
        }
        assert!(
            median(lookups) < Duration::from_millis(2),
            "slow picker lookup"
        );
        assert!(
            median(draws) < FRAME_BUDGET,
            "the open picker must draw within a frame"
        );

        model.set_tags(vec!["new/area".into()]);
        let InputMode::Picker(picker) = &model.input else {
            panic!("picker closed")
        };
        let updated = lomo_tui::menu::entries(&model, picker);
        let labels: Vec<_> = updated
            .iter()
            .filter(|e| e.label.starts_with('#'))
            .map(|e| e.label.as_str())
            .collect();
        assert_eq!(labels, ["#new", "#new/area"]);
    }

    #[test]
    fn first_paint_stays_bounded_after_commits() {
        let fixture = RuntimeFixture::new().expect("fixture");
        fixture.seed(500).expect("seeded workspace");
        let mut samples = Vec::with_capacity(SAMPLES);
        let mut last_shape = (0_usize, 0_usize);
        for round in 0..SAMPLES {
            fixture
                .runtime
                .session
                .create_memo(lomo_application::CreateMemoRequest {
                    operation_id: OperationId::parse(&format!("op-boot-{round}"))
                        .expect("operation id"),
                    relative_path: Some(
                        RelativeWorkspacePath::parse("2026_09_13.md").expect("path"),
                    ),
                    time_token: Some("10:00:00".to_owned()),
                    content: format!("bootstrap sample bump {round}"),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: Vec::new(),
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                })
                .expect("commit bump");
            let start = Instant::now();
            let model = lomo_tui::ops::bootstrap_model(
                &fixture.runtime,
                lomo_tui::model::AppModel::new(120, 40),
            )
            .expect("bootstrap");
            samples.push(start.elapsed());
            let View::Feed(feed) = &model.view else {
                panic!("bootstrap lands on the feed");
            };
            last_shape = (feed.memos.len(), model.tags().len());
        }
        let elapsed = median(samples.clone());
        assert!(
            elapsed < Duration::from_millis(50),
            "startup bootstrap must stay a bounded page, not a full-library \
             walk; 500+9 memos: median {elapsed:?} of {samples:?} (last run \
             loaded {} cards, {} tags)",
            last_shape.0,
            last_shape.1
        );
    }

    /// Queue two body hydrations of the same class behind a latched worker,
    /// then cancel a third request mid-queue: the displaced and cancelled
    /// jobs must never reach the executor — stale work is dropped at the lane,
    /// not executed and then thrown away.
    #[test]
    fn stale_queued_work_is_dropped_before_execution() {
        use lomo_tui::executor::{Scheduler, Submit};
        use lomo_tui::model::{Pending, PendingKind, Req};

        let fixture = RuntimeFixture::new().expect("fixture");
        let runtime = std::sync::Arc::new(fixture.runtime);
        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let release_rx = std::sync::Mutex::new(release_rx);
        let executed = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let runner: lomo_tui::executor::Runner = {
            let executed = std::sync::Arc::clone(&executed);
            std::sync::Arc::new(move |_runtime, effect, _outbox, _token| {
                let req = effect.req();
                executed.lock().expect("record").push(req);
                if matches!(effect, Effect::Tags { .. }) {
                    entered_tx.send(req).expect("entered");
                    release_rx.lock().expect("gate").recv().expect("release");
                }
                Ok(lomo_tui::effects::RuntimeMessage::Changed {
                    req,
                    status: "done".to_owned(),
                })
            })
        };
        let slot = std::sync::Arc::new(lomo_tui::ops::RuntimeSlot::ready(runtime));
        let scheduler = Scheduler::spawn_with(&slot, &runner).expect("scheduler");
        let mut pending = Pending::default();
        let issue = |pending: &mut Pending, serial: u64, effect: fn(Req) -> Effect| {
            let req = Req(serial);
            pending.register(req, PendingKind::Mutation);
            scheduler.submit(pending, effect(req))
        };
        // Latch the query lane: the tags job is inside the executor.
        assert!(matches!(
            issue(&mut pending, 1, |req| Effect::Tags { req }),
            Submit::Queued
        ));
        entered_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("the tags job is inside the executor");
        // Two same-class body hydrations queue up; the second supersedes the
        // first before it can run.
        assert!(matches!(
            issue(&mut pending, 2, |req| Effect::Bodies {
                req,
                versions: Vec::new()
            }),
            Submit::Queued
        ));
        assert!(matches!(
            issue(&mut pending, 3, |req| Effect::Bodies {
                req,
                versions: Vec::new()
            }),
            Submit::Queued
        ));
        assert!(
            !pending.contains(Req(2)),
            "a superseded same-class request is cancelled at admission"
        );
        // A request revoked mid-queue is likewise never executed.
        assert!(matches!(
            issue(&mut pending, 4, |req| Effect::Date {
                req,
                text: "today".to_owned()
            }),
            Submit::Queued
        ));
        pending.cancel(Req(4));
        release_tx.send(Req(1)).expect("release the latch");
        let mut replies = Vec::new();
        for _ in 0..2 {
            replies.push(
                scheduler
                    .replies()
                    .recv_timeout(Duration::from_secs(5))
                    .expect("live jobs reply"),
            );
        }
        let ran = executed.lock().expect("executed").clone();
        assert_eq!(
            ran,
            &[Req(1), Req(3)],
            "only live work may reach the executor — the displaced and \
             cancelled requests were dropped before execution: {ran:?} \
             (replies {replies:?})"
        );
        scheduler
            .finish(Duration::from_secs(2))
            .expect("bounded shutdown");
    }

    /// A reconcile parked on the maintenance lane must not delay a page
    /// request on the query lane — fast paths never queue behind slow paths.
    #[test]
    fn a_slow_maintenance_job_cannot_starve_queries() {
        use lomo_tui::effects::{FeedRequest, PageIntent};
        use lomo_tui::executor::{Scheduler, Submit};
        use lomo_tui::model::{FeedKind, Pending, PendingKind, Req};

        let fixture = RuntimeFixture::new().expect("fixture");
        let runtime = std::sync::Arc::new(fixture.runtime);
        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
        let release_rx = std::sync::Mutex::new(release_rx);
        let runner: lomo_tui::executor::Runner =
            std::sync::Arc::new(move |_runtime, effect, _outbox, _token| {
                if matches!(effect, Effect::Reconcile { .. }) {
                    entered_tx.send(()).expect("entered");
                    release_rx.lock().expect("gate").recv().expect("release");
                }
                Ok(lomo_tui::effects::RuntimeMessage::Changed {
                    req: effect.req(),
                    status: "done".to_owned(),
                })
            });
        let slot = std::sync::Arc::new(lomo_tui::ops::RuntimeSlot::ready(runtime));
        let scheduler = Scheduler::spawn_with(&slot, &runner).expect("scheduler");
        let mut pending = Pending::default();
        pending.register(Req(1), PendingKind::Maintenance);
        assert!(matches!(
            scheduler.submit(
                &mut pending,
                Effect::Reconcile {
                    req: Req(1),
                    observed: None
                }
            ),
            Submit::Queued
        ));
        entered_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("reconcile entered the maintenance lane");
        pending.register(Req(2), PendingKind::FeedPage);
        assert!(matches!(
            scheduler.submit(
                &mut pending,
                Effect::Query(FeedRequest {
                    req: Req(2),
                    kind: FeedKind::Timeline,
                    query: lomo_tui::model::FeedQuery::default(),
                    intent: PageIntent::Initial,
                })
            ),
            Submit::Queued
        ));
        // The query reply arrives while the maintenance lane is still latched.
        let reply = scheduler
            .replies()
            .recv_timeout(Duration::from_secs(5))
            .expect("the query lane answers without waiting on maintenance");
        assert!(
            matches!(
                reply,
                lomo_tui::effects::RuntimeMessage::Changed { req, .. } if req == Req(2)
            ),
            "a query must not queue behind slow maintenance: {reply:?}"
        );
        drop(release_tx);
        scheduler
            .finish(Duration::from_secs(2))
            .expect("bounded shutdown");
    }

    /// A full lane must refuse admission instantly — a blocking `send` on the
    /// UI path freezes every keystroke (the probe itself would hang on a
    /// blocking implementation, so the assertion is the refusal itself).
    #[test]
    fn a_saturated_lane_refuses_instead_of_blocking_the_ui() {
        use lomo_tui::executor::{LANE_QUEUE_DEPTH, Refusal, Scheduler, Submit};
        use lomo_tui::model::{Pending, PendingKind, Req};

        let fixture = RuntimeFixture::new().expect("fixture");
        let runtime = std::sync::Arc::new(fixture.runtime);
        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
        let release_rx = std::sync::Mutex::new(release_rx);
        let runner: lomo_tui::executor::Runner =
            std::sync::Arc::new(move |_runtime, effect, _outbox, _token| {
                if matches!(effect, Effect::Pin { .. }) {
                    entered_tx.send(()).expect("entered");
                    release_rx.lock().expect("gate").recv().expect("release");
                }
                Ok(lomo_tui::effects::RuntimeMessage::Changed {
                    req: effect.req(),
                    status: "done".to_owned(),
                })
            });
        let slot = std::sync::Arc::new(lomo_tui::ops::RuntimeSlot::ready(runtime));
        let scheduler = Scheduler::spawn_with(&slot, &runner).expect("scheduler");
        let mut pending = Pending::default();
        let id = lomo_workspace::MemoId::parse("memo-1").expect("memo id");
        let pin = |serial: u64| Effect::Pin {
            req: Req(serial),
            id: id.clone(),
            pinned: true,
        };
        pending.register(Req(1), PendingKind::Mutation);
        assert!(matches!(
            scheduler.submit(&mut pending, pin(1)),
            Submit::Queued
        ));
        entered_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("the first pin latched the mutate worker");
        for serial in 2..=u64::try_from(LANE_QUEUE_DEPTH + 1).expect("capacity fits u64") {
            pending.register(Req(serial), PendingKind::Mutation);
            assert!(
                matches!(scheduler.submit(&mut pending, pin(serial)), Submit::Queued),
                "the bounded lane admits up to its depth: {serial}"
            );
        }
        pending.register(Req(500), PendingKind::Mutation);
        let start = Instant::now();
        let outcome = scheduler.submit(&mut pending, pin(500));
        assert!(
            matches!(outcome, Submit::Refused(Refusal::Saturated)),
            "a full lane refuses the request — it must never block the UI \
             thread waiting for room: {outcome:?}"
        );
        assert!(
            start.elapsed() < Duration::from_secs(1),
            "admission is a nonblocking try: {:?}",
            start.elapsed()
        );
        drop(release_tx);
        scheduler
            .finish(Duration::from_secs(2))
            .expect("bounded shutdown");
    }
}
