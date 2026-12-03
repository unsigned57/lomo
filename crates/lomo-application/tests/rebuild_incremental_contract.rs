//! Behavior Contract:
//! Capability: bounded, verified scan I/O; owner: lomo-application; priority: P1.
//! Scenarios:
//! - Given many memos in one dated document, when first indexing, then history chains overlap
//!   within the same eight-lane budget and all memo/history facts match a fresh scan.
//! - Given a failed memo history write, siblings drain before failure, no partial rows publish,
//!   and reopening the same private projection recovers all 24 memos.
//!   RED: reports/manual/trash-index-picker/index-red.log (memo histories stayed serial).
//!   GREEN: reports/manual/trash-index-picker/index-green.log.
//! - Given existing history, when a fresh projection indexes it, then each immutable object
//!   is read once while canonical heads still receive a separate freshness observation.
//! - Given independent Markdown documents, when indexing, then source reads share bounded
//!   batches and the projection equals a fresh scan, including memo bodies and history.
//! - Given blocked identity writes in independent documents, when indexing, then at most
//!   eight document chains overlap and all finish before the complete projection is exposed.
//! - Given one rejected identity write, when sibling chains run, then all workers finish,
//!   the original error surfaces, no partial projection is published, and a retry recovers.
//!
//! - Given twelve externally changed documents, when a scoped rebuild runs, then independent
//!   identity writes overlap through the same bounded lane and all 36 memos publish together.
//!   RED/GREEN: reports/workspace-scaling/incremental-parallel-*.log.
//! - Given existing heads and tips, when rebuilding, then graph admission batches their reads
//!   instead of issuing two singleton platform callbacks for every memo.
//!
//! TDD proof (history batching): workspace-scaling/history-red.log (48 singleton batches),
//! workspace-scaling/history-green.log; command: `cargo test -p lomo-application --locked`
//! `--test rebuild_incremental_contract cold_rebuild_batches_existing_heads_and_tips`.
//! Bulk metadata control: first import of new large record directories uses bulk observation,
//! while small edits to large directories use exact metadata targets. Neither weakens byte CAS.
//! RED/GREEN: workspace-scaling/bulk-metadata-*.log.
//! Complete inventory control: a 12-note delta in 120 existing heads still uses exact targets;
//! RED/GREEN: workspace-scaling/complete-parent-inventory-*.log.
//! Post-write observation budget: each directory starts enumeration once per dirty reconcile;
//! verified writes refresh only their own metadata, with unchanged cold projection outcomes.
//! RED/GREEN: workspace-scaling/metadata-inspect-*.log.
//! Own-write presence control: verified heads created during document scan override the old
//! listing's absence; RED/GREEN: workspace-scaling/own-write-presence-*.log.
//! Inventory absence proof: complete listings prevent optional tombstone/state-head reads for
//! records absent from that same listing. RED/GREEN: workspace-scaling/absence-*.log.
//! Observable outcomes: platform source reads and complete projection equivalence.
//! TDD proof: RED/GREEN evidence in reports/path-optimization/scan-io-*.log.
//! Concurrent scan proof: reports/path-optimization-round2/concurrent-*.log.
//! Excludes: device latency, concurrent external changes after the final head observation.
//!
// adversarial-audit: reconcile cost must be proportional to the change set, not the
// library, and a scoped reconcile must produce the same projection a fresh full
// materialize produces from the same durable facts.
//!
//! Invariant under test:
//! - `rebuild_projection` detects the file-level delta between the current listing and
//!   the snapshot persisted with the last projection commit, then re-parses only the
//!   documents and re-walks only the `.lomo` sub-graphs those paths can affect.
//! - `reconcile_observed_paths` accepts the watcher's changed-path evidence and applies
//!   the same scoped pass; anything whose scope cannot be proven falls back to the full
//!   scan, which remains the truth rebuilder.
//! - Either way the result is indistinguishable from a sibling session that materialized
//!   the same workspace from scratch.
//!
//! Observable evidence: a counting `PlatformActionExecutor` records every
//! `ReadToExchange`; a scoped reconcile of one document must keep that count bounded by
//! the document's own fact set, independent of total library size. Deleted durable
//! records are scoped when their authority still resolves — an unclaimed state object,
//! a hash-named identity map — and known inert `.lomo` control families never provoke
//! a fact re-read, while anything unproven still falls back to the full scan. The same
//! executor records the widest all-`ListChildren` batch: the recursive walk must fan
//! independent directory chains into shared bounded batches instead of one batch per
//! directory.

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "adversarial audit tests fail closed with panics on missing facts"
)]
mod tests {
    use std::{
        collections::BTreeMap,
        fs,
        path::{Path, PathBuf},
        sync::{
            Arc, Mutex,
            atomic::{AtomicUsize, Ordering},
        },
        time::Duration,
    };

    use lomo_application::{
        MemoFilters, MemoQuery, MemoSort, WorkspaceSession, WorkspaceSessionConfig,
    };
    use lomo_core::{
        CapabilityToken, PageSize, PlatformAction, PlatformActionBatch, PlatformActionExecutor,
        PlatformBatchResult, RelativeWorkspacePath,
    };
    use lomo_platform_fs::FsPlatformActionExecutor;
    use lomo_workspace::{MemoId, WorkspaceGenerationId, WorkspaceRootId};
    use tempfile::tempdir;

    /// Counts platform reads so reconcile cost is observable without timing.
    struct CountingExecutor {
        inner: Arc<FsPlatformActionExecutor>,
        reads: AtomicUsize,
        /// Widest all-`ListChildren` batch submitted so far — the fan-out evidence for the
        /// bounded-parallel enumeration contract.
        max_listing_batch: AtomicUsize,
        max_history_read_batch: AtomicUsize,
        history_object_reads: AtomicUsize,
        singleton_history_batches: AtomicUsize,
        tombstone_reads: AtomicUsize,
        state_head_reads: AtomicUsize,
        listing_starts: Mutex<BTreeMap<String, usize>>,
        record_inspections: AtomicUsize,
        max_markdown_read_batch: AtomicUsize,
    }

    impl CountingExecutor {
        fn reads(&self) -> usize {
            self.reads.load(Ordering::SeqCst)
        }
        fn max_listing_batch(&self) -> usize {
            self.max_listing_batch.load(Ordering::SeqCst)
        }
        fn reset(&self) {
            self.reads.store(0, Ordering::SeqCst);
            self.tombstone_reads.store(0, Ordering::SeqCst);
            self.state_head_reads.store(0, Ordering::SeqCst);
            self.listing_starts.lock().expect("listing counts").clear();
            self.record_inspections.store(0, Ordering::SeqCst);
            self.max_listing_batch.store(0, Ordering::SeqCst);
        }
    }

    impl PlatformActionExecutor for CountingExecutor {
        fn execute(
            &self,
            batch: &PlatformActionBatch,
        ) -> Result<PlatformBatchResult, lomo_core::LomoError> {
            if !batch.actions().is_empty()
                && batch
                    .actions()
                    .iter()
                    .all(|action| matches!(action, PlatformAction::ListChildren { .. }))
            {
                self.max_listing_batch
                    .fetch_max(batch.actions().len(), Ordering::SeqCst);
            }
            let history_reads = batch
                .actions()
                .iter()
                .filter(|action| {
                    matches!(action, PlatformAction::Read { path, .. }
                    if path.as_str().starts_with(".lomo/history/"))
                })
                .count();
            if history_reads == 1 && batch.actions().len() == 1 {
                self.singleton_history_batches
                    .fetch_add(1, Ordering::SeqCst);
            }
            self.max_history_read_batch
                .fetch_max(history_reads, Ordering::SeqCst);
            let markdown_reads = batch.actions().iter().filter(|action| {
                matches!(action, PlatformAction::Read { path, .. } if Path::new(path.as_str()).extension().is_some_and(|ext| ext.eq_ignore_ascii_case("md")))
            }).count();
            self.max_markdown_read_batch
                .fetch_max(markdown_reads, Ordering::SeqCst);
            self.record_inspections.fetch_add(
                batch
                    .actions()
                    .iter()
                    .filter(|action| {
                        matches!(action, PlatformAction::Inspect {
                            target: lomo_core::WorkspaceTarget::Relative(path),
                            ..
                        }
                        if Path::new(path.as_str()).extension()
                            .is_some_and(|extension| extension.eq_ignore_ascii_case("rec")))
                    })
                    .count(),
                Ordering::SeqCst,
            );
            for action in batch.actions() {
                if let PlatformAction::ListChildren {
                    target,
                    cursor: None,
                    ..
                } = action
                {
                    let parent = match target {
                        lomo_core::WorkspaceTarget::Root => "/",
                        lomo_core::WorkspaceTarget::Relative(path) => path.as_str(),
                    };
                    *self
                        .listing_starts
                        .lock()
                        .expect("listing counts")
                        .entry(parent.to_owned())
                        .or_default() += 1;
                }
            }
            for action in batch.actions() {
                if let PlatformAction::Read { path, .. } = action {
                    if path.as_str().starts_with(".lomo/history/v2/tombstones/") {
                        self.tombstone_reads.fetch_add(1, Ordering::SeqCst);
                    }
                    if path.as_str().starts_with(".lomo/state/v2/heads/") {
                        self.state_head_reads.fetch_add(1, Ordering::SeqCst);
                    }
                }
                if matches!(action, PlatformAction::Read { path, .. }
                    if path.as_str().starts_with(".lomo/history/v2/objects/"))
                {
                    self.history_object_reads.fetch_add(1, Ordering::SeqCst);
                }
                if matches!(
                    action,
                    PlatformAction::ReadToExchange { .. } | PlatformAction::Read { .. }
                ) {
                    self.reads.fetch_add(1, Ordering::SeqCst);
                }
            }
            self.inner.execute(batch)
        }
    }

    struct Ctx {
        session: WorkspaceSession,
        workspace: PathBuf,
        state_dir: PathBuf,
        counting: Arc<CountingExecutor>,
        /// The session's projection root — `store_meta` telemetry counters are
        /// readable here through a second `Store::open_projection` handle.
        cache_dir: PathBuf,
        _dirs: Vec<tempfile::TempDir>,
    }

    /// Private fixture directories are positional; the index is a fixture slot, not data.
    fn fixture_dir(dirs: &[tempfile::TempDir], index: usize) -> &Path {
        dirs.get(index).expect("fixture dir slot").path()
    }

    fn copy_control_db(src_state: &Path, dst_state: &Path) {
        let src_path = src_state.join("control.db");
        if !src_path.exists() {
            return;
        }
        let src = rusqlite::Connection::open(src_path).expect("open src control.db");
        let mut dst =
            rusqlite::Connection::open(dst_state.join("control.db")).expect("open dst control.db");
        let backup = rusqlite::backup::Backup::new(&src, &mut dst).expect("init control.db backup");
        backup
            .run_to_completion(100, Duration::ZERO, None)
            .expect("complete control.db backup");
    }

    fn open_session_with_control(workspace: &Path, src_state: Option<&Path>) -> Ctx {
        let dirs = (0..6)
            .map(|_| tempdir().expect("fixture dir"))
            .collect::<Vec<_>>();
        let workspace_path = if workspace.as_os_str().is_empty() {
            fixture_dir(&dirs, 0).to_path_buf()
        } else {
            workspace.to_path_buf()
        };
        let state_dir = fixture_dir(&dirs, 1).to_path_buf();
        if let Some(src) = src_state {
            copy_control_db(src, &state_dir);
        }
        let real = Arc::new(FsPlatformActionExecutor::new(fixture_dir(&dirs, 4)).expect("exec"));
        let capability = CapabilityToken::parse("notes").expect("cap");
        real.bind_root(capability.clone(), &workspace_path)
            .expect("bind");
        let counting = Arc::new(CountingExecutor {
            inner: real,
            reads: AtomicUsize::new(0),
            max_listing_batch: AtomicUsize::new(0),
            max_history_read_batch: AtomicUsize::new(0),
            history_object_reads: AtomicUsize::new(0),
            singleton_history_batches: AtomicUsize::new(0),
            tombstone_reads: AtomicUsize::new(0),
            state_head_reads: AtomicUsize::new(0),
            listing_starts: Mutex::new(BTreeMap::new()),
            record_inspections: AtomicUsize::new(0),
            max_markdown_read_batch: AtomicUsize::new(0),
        });
        let executor: Arc<dyn PlatformActionExecutor> = Arc::<CountingExecutor>::clone(&counting);
        let cache_dir = fixture_dir(&dirs, 2).to_path_buf();
        let session = WorkspaceSession::open(
            WorkspaceSessionConfig {
                capability,
                root_id: WorkspaceRootId::Notes,
                workspace_generation: WorkspaceGenerationId::mint().expect("generation"),
                time_zone: "UTC".to_owned(),
                date_format: lomo_application::calendar::DateFormat::default(),
                state_dir: state_dir.clone(),
                cache_dir: cache_dir.clone(),
                runtime_dir: fixture_dir(&dirs, 3).to_path_buf(),
                exchange_dir: fixture_dir(&dirs, 4).to_path_buf(),
                media_stage_root: fixture_dir(&dirs, 5).to_path_buf(),
            },
            executor,
        )
        .expect("open");
        Ctx {
            session,
            workspace: workspace_path,
            state_dir,
            counting,
            cache_dir,
            _dirs: dirs,
        }
    }

    fn open_session(workspace: &Path) -> Ctx {
        open_session_with_control(workspace, None)
    }

    /// Opens a second, independent session on the same workspace and durable `control.db`:
    /// a fresh `cache_dir` means its open can only materialize from physical files + `control.db`.
    fn fresh_oracle(workspace: &Path, src_state: &Path) -> Ctx {
        open_session_with_control(workspace, Some(src_state))
    }

    /// `memos_per_doc` memos in each of `docs` dated documents. Day-of-month rolls over into
    /// the next month so large libraries still produce valid calendar dates.
    fn seed_docs(workspace: &Path, docs: usize, memos_per_doc: usize) {
        use std::fmt::Write;
        for doc in 0..docs {
            let mut text = String::new();
            for index in 0..memos_per_doc {
                write!(
                    text,
                    "- 10:{:02}:{:02}\nmemo {doc}.{index} #tag{doc}\n\n",
                    index / 60,
                    index % 60
                )
                .expect("seed write");
            }
            fs::write(
                workspace.join(format!("2026_{:02}_{:02}.md", 9 + doc / 20, 10 + doc % 20)),
                text,
            )
            .expect("seed doc");
        }
    }

    fn summaries(
        session: &WorkspaceSession,
        trash_only: bool,
    ) -> Vec<lomo_application::MemoSummary> {
        let query = MemoQuery {
            search_text: None,
            filters: MemoFilters {
                trash_only,
                ..MemoFilters::default()
            },
            sort: MemoSort::default(),
        };
        let mut items = Vec::new();
        let mut cursor = None;
        loop {
            let page = session
                .query_memos_page(
                    &query,
                    None,
                    cursor.as_ref(),
                    PageSize::new(256).expect("ps"),
                )
                .expect("summary page");
            items.extend(page.items);
            match page.next_cursor {
                Some(next) => cursor = Some(next),
                None => break,
            }
        }
        items
    }

    /// The complete observable projection: memo rows, bodies, lifecycle bits, pins,
    /// history windows, attachment references, tasks and aggregate state. Two
    /// projections are equivalent exactly when this dump is equal.
    fn dump(session: &WorkspaceSession) -> String {
        use std::fmt::Write;
        let mut out = String::new();
        for trash_only in [false, true] {
            for summary in summaries(session, trash_only) {
                let snapshot = session
                    .projected_memo(&summary.memo_id)
                    .expect("snapshot")
                    .expect("projected memo");
                write!(
                    out,
                    "{}|{}|{}|rev{}|p{}|t{}|{:?}|",
                    summary.memo_id,
                    summary.file_fingerprint,
                    summary.source_path,
                    summary.content_revision,
                    u8::from(summary.is_pinned),
                    u8::from(summary.is_trashed),
                    snapshot.body,
                )
                .expect("dump");
                let memo_id = MemoId::parse(&summary.memo_id).expect("memo id");
                let history = session.list_history(&memo_id, None, 64).expect("history");
                for rev in &history.items {
                    write!(
                        out,
                        "h{}:{}:{}|",
                        rev.revision, rev.record_id, rev.file_fingerprint
                    )
                    .expect("dump");
                }
            }
        }
        for item in session.observe_attachments().expect("attachment index") {
            write!(
                out,
                "att:{}:{}:{:?};",
                item.owner_key, item.relative_path, item.source
            )
            .expect("dump");
        }
        let sidebar = session.sidebar_projection().expect("sidebar");
        for tag in &sidebar.tag_counts {
            write!(out, "tag:{}:{};", tag.name, tag.count).expect("dump");
        }
        for task in session.list_tasks().expect("tasks") {
            write!(
                out,
                "task:{}:{}:{};",
                task.memo_id, task.line_index, task.done
            )
            .expect("dump");
        }
        out
    }

    /// The result of the same workspace under a scoped reconcile (the live session) must
    /// equal a sibling session that could only fully materialize the durable facts.
    fn assert_equivalent_to_fresh_scan(ctx: &Ctx) {
        let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
        assert_eq!(
            dump(&ctx.session),
            dump(&oracle.session),
            "incremental projection must match a fresh full materialize"
        );
    }

    /// Appends one new memo block without touching existing block bytes: the only
    /// external document modification whose memo identities stay resolvable, because
    /// durable identity binds to block-content hashes.
    fn append_memo(path: &Path, time: &str, body: &str) {
        use std::fmt::Write;
        let mut text = fs::read_to_string(path).expect("read doc");
        write!(text, "- {time}\n{body}\n\n").expect("append text");
        fs::write(path, text).expect("append memo");
    }

    #[test]
    fn modified_document_matches_fresh_materialize_with_bounded_reads() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        append_memo(
            &ctx.workspace.join("2026_09_12.md"),
            "10:04:00",
            "memo 2.4 added #tag2",
        );

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("reconcile");
        let reads = ctx.counting.reads();
        assert_equivalent_to_fresh_scan(&ctx);
        assert!(
            reads <= 24,
            "one modified document must not re-parse the library: {reads} file reads",
        );
    }

    #[test]
    fn deleted_document_matches_fresh_materialize() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        fs::remove_file(ctx.workspace.join("2026_09_12.md")).expect("delete doc");

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("reconcile");
        let reads = ctx.counting.reads();
        assert_equivalent_to_fresh_scan(&ctx);
        assert!(
            reads <= 24,
            "one deleted document must not re-parse the library: {reads} file reads",
        );
    }

    #[test]
    fn added_document_matches_fresh_materialize() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        fs::write(
            ctx.workspace.join("2026_10_01.md"),
            "- 10:00:00\nnew memo a\n\n- 10:01:00\nnew memo b\n\n",
        )
        .expect("add doc");

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("reconcile");
        let reads = ctx.counting.reads();
        assert_equivalent_to_fresh_scan(&ctx);
        assert!(
            reads <= 32,
            "one added document must not re-parse the library: {reads} file reads",
        );
    }

    #[test]
    fn observed_paths_reconcile_matches_fresh_materialize() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        append_memo(
            &ctx.workspace.join("2026_09_13.md"),
            "10:04:00",
            "memo 3.4 appended",
        );

        ctx.counting.reset();
        ctx.session
            .reconcile_observed_paths(&[
                RelativeWorkspacePath::parse("2026_09_13.md").expect("path")
            ])
            .expect("scoped reconcile");
        let reads = ctx.counting.reads();
        assert_equivalent_to_fresh_scan(&ctx);
        assert!(
            reads <= 24,
            "one reported path must scope the reconcile: {reads} file reads",
        );
    }

    #[test]
    fn unchanged_reconcile_reads_no_documents() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("idle reconcile");
        // A fixed-layout probe may read one durable marker; documents and record payloads
        // must never be re-read when the listing digest already matches the projection.
        assert!(
            ctx.counting.reads() <= 2,
            "an unchanged listing must not read document or record bytes: {}",
            ctx.counting.reads()
        );
    }

    #[test]
    fn scoped_reconcile_cost_does_not_grow_with_library_size() {
        for docs in [4_usize, 40] {
            let scratch = tempdir().expect("workspace");
            seed_docs(scratch.path(), docs, 4);
            let ctx = open_session(scratch.path());
            ctx.session.rebuild_projection().expect("seed rebuild");
            append_memo(
                &ctx.workspace.join("2026_09_10.md"),
                "10:04:00",
                "memo 0.4 appended",
            );
            ctx.counting.reset();
            ctx.session.rebuild_projection().expect("reconcile");
            assert!(
                ctx.counting.reads() <= 24,
                "{docs} documents in library, one changed: {} reads must stay bounded by the change",
                ctx.counting.reads()
            );
        }
    }

    #[test]
    fn unscoped_lomo_path_falls_back_to_full_scan() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        let unknown = ctx.workspace.join(".lomo/unknown-layout/blob.bin");
        fs::create_dir_all(unknown.parent().expect("parent")).expect("dir");
        fs::write(&unknown, b"opaque").expect("opaque record");

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("reconcile");
        // An unclassifiable `.lomo` change must re-verify the whole workspace rather
        // than guess a scope: the read count covers every document again.
        assert!(
            ctx.counting.reads() >= 6,
            "a blocked scope must run the full scan: {} reads",
            ctx.counting.reads()
        );
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn sync_control_tree_writes_never_reach_the_listing_diff() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 4, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        // `.lomo/sync` is transport control state — peer heads, cursors, inflight
        // records. None of it is a memo document or a supported durable record, so a
        // sync write must leave the committed listing digest and the reconcile cost
        // untouched: the diff baseline never sees these paths at all.
        let sync_dir = ctx.workspace.join(".lomo/sync/v1");
        fs::create_dir_all(&sync_dir).expect("sync dir");
        fs::write(sync_dir.join("peer-a-head.rec"), b"peer-head").expect("sync record");
        fs::write(sync_dir.join("cursor.bin"), b"cursor").expect("sync blob");
        fs::write(ctx.workspace.join(".lomo/sync/tmp-partial"), b"partial").expect("sync tmp");

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("reconcile");
        assert!(
            ctx.counting.reads() <= 2,
            "sync churn must not re-read the workspace: {} reads",
            ctx.counting.reads()
        );
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn observed_sync_paths_are_inert_for_scoped_reconcile() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 4, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        let sync_dir = ctx.workspace.join(".lomo/sync/v1");
        fs::create_dir_all(&sync_dir).expect("sync dir");
        fs::write(sync_dir.join("peer-b-head.rec"), b"peer-head").expect("sync record");

        ctx.counting.reset();
        ctx.session
            .reconcile_observed_paths(&[RelativeWorkspacePath::parse(
                ".lomo/sync/v1/peer-b-head.rec",
            )
            .expect("path")])
            .expect("scoped reconcile");
        assert!(
            ctx.counting.reads() <= 2,
            "a watcher-reported sync path must not scope or re-read the workspace: {} reads",
            ctx.counting.reads()
        );
        assert_equivalent_to_fresh_scan(&ctx);
    }

    /// The reconcile fallback/skip instrumentation is observable state: a pass that
    /// re-materialized the projection bumps `reconcile_fallback_total`, every committed
    /// pass adds the `.lomo/sync` subtrees its enumeration excluded to
    /// `reconcile_skipped_sync_v1_total`, and a digest-matched no-op commits nothing.
    #[test]
    fn reconcile_telemetry_counts_fallbacks_and_skipped_sync_subtrees() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 3, 2);
        let sync_dir = scratch.path().join(".lomo/sync/v1");
        fs::create_dir_all(&sync_dir).expect("sync dir");
        fs::write(sync_dir.join("peer-head.rec"), b"peer-head").expect("sync record");

        // First mount has no committed listing baseline, so it must materialize —
        // that is exactly the fallback the counter exists to measure.
        let ctx = open_session(scratch.path());
        let counters = |ctx: &Ctx| {
            lomo_store::Store::open_projection(&ctx.cache_dir)
                .and_then(|store| store.reconcile_telemetry())
                .expect("telemetry read")
        };
        let (fallbacks, skipped) = counters(&ctx);
        assert_eq!(fallbacks, 1, "first mount materializes once");
        assert_eq!(skipped, 1, "the .lomo/sync subtree was skipped once");

        // A digest-matched reconcile stays write-free: telemetry never moves.
        ctx.session.rebuild_projection().expect("no-op reconcile");
        assert_eq!(counters(&ctx), (fallbacks, skipped));

        // A real document change commits a scoped pass that excluded the same sync
        // subtree again: the skip counter accumulates without a new fallback.
        append_memo(
            &ctx.workspace.join("2026_09_10.md"),
            "10:04:00",
            "memo added #tag0",
        );
        ctx.session.rebuild_projection().expect("reconcile");
        assert_eq!(
            counters(&ctx),
            (fallbacks, skipped + 1),
            "committed reconcile counts the skipped subtree, no new fallback"
        );
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn operations_and_staging_churn_is_inert() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        // `.lomo/operations` and `.lomo/migration-staging` are engine-owned control
        // families that never project: present or removed, they join only the committed
        // listing rows — never a fact re-read and never the full-scan fallback.
        let operations = ctx.workspace.join(".lomo/operations");
        let staging = ctx.workspace.join(".lomo/migration-staging");
        fs::create_dir_all(&operations).expect("operations dir");
        fs::create_dir_all(&staging).expect("staging dir");
        fs::write(operations.join("op-1.rec"), b"intent").expect("op record");
        fs::write(staging.join("staged.bin"), b"staged").expect("staged blob");

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("reconcile");
        assert!(
            ctx.counting.reads() <= 2,
            "inert .lomo families must not re-read the workspace: {} reads",
            ctx.counting.reads()
        );

        fs::remove_file(operations.join("op-1.rec")).expect("remove op record");
        fs::remove_file(staging.join("staged.bin")).expect("remove staged blob");
        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("reconcile");
        assert!(
            ctx.counting.reads() <= 2,
            "inert .lomo family removals must stay scoped: {} reads",
            ctx.counting.reads()
        );
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn first_index_provisions_control_rows_without_probing_workspace_records() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 12, 4);
        let ctx = open_session(scratch.path());
        assert_eq!(
            ctx.counting.record_inspections.load(Ordering::SeqCst),
            0,
            "first index may discover legacy namespaces but must not probe individual records"
        );
        assert_eq!(summaries(&ctx.session, false).len(), 48);
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn dirty_reconcile_observes_written_paths_without_reenumerating_their_siblings() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 1, 2);
        let ctx = open_session(scratch.path());
        fs::write(
            scratch.path().join("2026_12_31.md"),
            "- 11:00\nnew first\n\n- 12:00\nnew second\n\n",
        )
        .expect("external document");
        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("dirty reconcile");
        let starts = ctx
            .counting
            .listing_starts
            .lock()
            .expect("listing counts")
            .clone();
        assert!(
            starts.contains_key("/"),
            "the full initial inventory must still run"
        );
        assert!(
            starts.values().all(|count| *count == 1),
            "post-write fingerprints must observe exact targets instead of listing large parents again: {starts:?}"
        );
        assert_eq!(summaries(&ctx.session, false).len(), 4);
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn changed_batch_larger_than_one_lane_uses_complete_inventory_for_parent_size() {
        use std::fmt::Write as _;

        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 30, 4);
        let ctx = open_session(scratch.path());
        let mut source = String::new();
        for index in 0..12 {
            writeln!(source, "- 11:{index:02}\nnew memo {index}\n").expect("format fixture memo");
        }
        fs::write(scratch.path().join("2026_12_31.md"), source).expect("external document");
        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("dirty reconcile");
        let starts = ctx
            .counting
            .listing_starts
            .lock()
            .expect("listing counts")
            .clone();
        assert!(
            starts.values().all(|count| *count == 1),
            "small delta inside large existing parents must use their complete membership: {starts:?}"
        );
        assert_eq!(summaries(&ctx.session, false).len(), 132);
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn cold_and_scoped_rebuild_issue_zero_legacy_control_reads() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        let ctx = open_session(scratch.path());
        assert_eq!(
            ctx.counting.history_object_reads.load(Ordering::SeqCst),
            0,
            "cold rebuild must read history from control.db, not workspace files"
        );
        assert_eq!(
            ctx.counting.max_history_read_batch.load(Ordering::SeqCst),
            0
        );
        assert_eq!(ctx.counting.tombstone_reads.load(Ordering::SeqCst), 0);
        assert_eq!(ctx.counting.state_head_reads.load(Ordering::SeqCst), 0);
        assert_eq!(summaries(&ctx.session, false).len(), 24);
        assert_equivalent_to_fresh_scan(&ctx);

        ctx.counting.reset();
        append_memo(
            &ctx.workspace.join("2026_09_10.md"),
            "12:00:00",
            "new third memo",
        );
        ctx.session
            .rebuild_projection()
            .expect("scoped rebuild with appended memo");
        assert_eq!(ctx.counting.history_object_reads.load(Ordering::SeqCst), 0);
        assert_eq!(ctx.counting.tombstone_reads.load(Ordering::SeqCst), 0);
        assert_eq!(ctx.counting.state_head_reads.load(Ordering::SeqCst), 0);
        assert_eq!(summaries(&ctx.session, false).len(), 25);
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn complete_inventory_avoids_reading_absent_state_heads_for_discovered_memos() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 1, 2);
        let ctx = open_session(scratch.path());
        fs::write(
            scratch.path().join("2026_12_31.md"),
            "- 11:00\nnew first\n\n- 12:00\nnew second\n\n",
        )
        .expect("external document");
        ctx.counting.reset();
        ctx.session
            .rebuild_projection()
            .expect("scoped document refresh");
        assert_eq!(
            ctx.counting.state_head_reads.load(Ordering::SeqCst),
            0,
            "unlisted state heads are unattested, not per-memo missing-file probes"
        );
        assert_eq!(summaries(&ctx.session, false).len(), 4);
        assert_equivalent_to_fresh_scan(&ctx);
    }

    #[test]
    fn cold_rebuild_batches_independent_markdown_reads() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 12, 2);
        let cold = open_session(scratch.path());
        let widest = cold.counting.max_markdown_read_batch.load(Ordering::SeqCst);
        assert!(
            (2..=8).contains(&widest),
            "independent source reads must use the bounded read lane, widest={widest}"
        );
        assert_equivalent_to_fresh_scan(&cold);
    }

    struct RejectMarkdownExecutor {
        inner: FsPlatformActionExecutor,
        rejected: RelativeWorkspacePath,
    }

    impl PlatformActionExecutor for RejectMarkdownExecutor {
        fn execute(
            &self,
            batch: &PlatformActionBatch,
        ) -> Result<PlatformBatchResult, lomo_core::LomoError> {
            if batch.actions().iter().any(|action| {
                matches!(
                    action,
                    PlatformAction::Read { path, .. } | PlatformAction::ReadToExchange { path, .. }
                        if path == &self.rejected
                )
            }) {
                return Err(lomo_application::error::storage(
                    "injected_markdown_failure",
                    "fixture rejects one markdown read",
                ));
            }
            self.inner.execute(batch)
        }
    }

    #[test]
    fn failed_document_scan_drains_workers_and_never_publishes_partial_rows() {
        let dirs = (0..6)
            .map(|_| tempdir().expect("fixture dir"))
            .collect::<Vec<_>>();
        let workspace = fixture_dir(&dirs, 0);
        seed_docs(workspace, 12, 2);
        let cache_dir = fixture_dir(&dirs, 2).to_path_buf();
        let capability = CapabilityToken::parse("notes").expect("cap");
        let inner = FsPlatformActionExecutor::new(fixture_dir(&dirs, 4)).expect("executor");
        inner
            .bind_root(capability.clone(), workspace)
            .expect("bind");
        let executor: Arc<dyn PlatformActionExecutor> = Arc::new(RejectMarkdownExecutor {
            inner,
            rejected: RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
        });
        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: WorkspaceGenerationId::mint().expect("generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: fixture_dir(&dirs, 1).to_path_buf(),
            cache_dir: cache_dir.clone(),
            runtime_dir: fixture_dir(&dirs, 3).to_path_buf(),
            exchange_dir: fixture_dir(&dirs, 4).to_path_buf(),
            media_stage_root: fixture_dir(&dirs, 5).to_path_buf(),
        };
        let Err(error) = WorkspaceSession::open(config, executor) else {
            panic!("rejected read must fail the scan");
        };
        assert_eq!(error.code(), "injected_markdown_failure");
        let store = lomo_store::Store::open_projection(&cache_dir).expect("projection");
        assert_eq!(
            store
                .query_count(&MemoQuery {
                    search_text: None,
                    filters: MemoFilters::default(),
                    sort: MemoSort::default(),
                })
                .expect("count"),
            0,
            "a failed scan cannot publish partial rows"
        );
        drop(store);
        let recovered = open_session(workspace);
        assert_eq!(summaries(&recovered.session, false).len(), 24);
        assert_equivalent_to_fresh_scan(&recovered);
    }

    #[test]
    fn workspace_listing_uses_bounded_fanout_batches() {
        let scratch = tempdir().expect("workspace");
        seed_docs(scratch.path(), 6, 4);
        fs::create_dir_all(scratch.path().join(".trash")).expect("trash dir");
        fs::create_dir_all(scratch.path().join("archive_a")).expect("archive a dir");
        fs::create_dir_all(scratch.path().join("archive_b")).expect("archive b dir");
        fs::write(scratch.path().join("archive_a/note_a.md"), "- 10:00\na\n").expect("note a");
        fs::write(scratch.path().join("archive_b/note_b.md"), "- 10:00\nb\n").expect("note b");
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed rebuild");

        ctx.counting.reset();
        ctx.session.rebuild_projection().expect("idle reconcile");
        assert!(
            ctx.counting.max_listing_batch() > 1,
            "the recursive listing must fan directories into shared batches: {} was the widest",
            ctx.counting.max_listing_batch()
        );
        assert!(
            ctx.counting.max_listing_batch() <= 8,
            "the listing fan-out stays bounded by the read lane: {}",
            ctx.counting.max_listing_batch()
        );
    }
}
