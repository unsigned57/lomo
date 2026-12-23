use std::sync::Arc;

use lomo_tui::error::TuiError;
use lomo_tui::model::{
    AppModel, BodyState, FeedState, LoadStatus, MemoCard, PendingKind, Req, View,
};
use lomo_workspace::MemoId;

pub type TestResult = Result<(), Box<dyn std::error::Error>>;

#[must_use]
pub fn version(id: MemoId) -> lomo_application::MemoVersion {
    lomo_application::MemoVersion {
        id,
        revision: 1,
        fingerprint: "version-1".to_owned(),
    }
}

#[must_use]
pub fn revision(revision: u64, stamp: &str, preview: &str) -> lomo_tui::model::RevisionRow {
    lomo_tui::model::RevisionRow {
        record_id: format!("record-{revision}"),
        revision,
        stamp: stamp.to_owned(),
        preview: preview.to_owned(),
    }
}

#[must_use]
pub fn history(
    id: MemoId,
    revisions: Vec<lomo_tui::model::RevisionRow>,
) -> lomo_tui::model::MemoHistory {
    lomo_tui::model::MemoHistory {
        version: version(id),
        revisions,
    }
}

#[must_use]
pub fn task_target(memo_id: MemoId) -> lomo_application::TaskTarget {
    lomo_application::TaskTarget {
        version: version(memo_id),
        start: 2,
        end: 5,
    }
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn memo(id: &str, body: &str) -> Result<MemoCard, TuiError> {
    Ok(MemoCard {
        id: MemoId::parse(id)?,
        date: "2026-09-11".to_owned(),
        time: "12:00".to_owned(),
        summary: body.to_owned(),
        body: BodyState::Ready(Arc::new(lomo_tui::content::MemoBody::parse(
            body.to_owned(),
        )?)),
        tags: Vec::new(),
        attachments: Vec::new(),
        fingerprint: "version-1".to_owned(),
        revision: 1,
        pinned: false,
        trashed: false,
        excerpt: None,
    })
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn model_with_memos(count: usize, width: u16, height: u16) -> Result<AppModel, TuiError> {
    let mut model = AppModel::new(width, height);
    if let View::Feed(feed) = &mut model.view {
        feed.memos = (0..count)
            .map(|index| memo(&format!("memo-{index}"), &format!("Body {index}: 阅读内容")))
            .collect::<Result<_, _>>()?;
        feed.load = LoadStatus::Ready;
        feed.total =
            Some(u64::try_from(count).map_err(|error| TuiError::config(error.to_string()))?);
        feed.reconcile();
    }
    Ok(model)
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn feed(model: &AppModel) -> Result<&FeedState, &'static str> {
    if let View::Feed(feed) = &model.view {
        Ok(feed)
    } else {
        Err("expected the memo feed")
    }
}

/// Visible rows use the measured content area and the same scroll offset as drawing.
///
/// # Errors
/// The current screen must be the feed.
pub fn visible_feed(
    model: &AppModel,
) -> Result<Vec<lomo_tui::feed_layout::FeedLine>, &'static str> {
    let area = lomo_tui::ui::layout_for(model).content;
    let window = lomo_tui::feed_layout::feed_window(feed(model)?, area.width, area.height);
    Ok(window
        .rows
        .into_iter()
        .skip(window.top)
        .take(usize::from(area.height))
        .collect())
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn feed_mut(model: &mut AppModel) -> Result<&mut FeedState, &'static str> {
    if let View::Feed(feed) = &mut model.view {
        Ok(feed)
    } else {
        Err("expected the memo feed")
    }
}

/// Registers a live page request on the current feed — the state `reload_feed`
/// produces while its `Effect::Query` is in flight, without executing the query.
/// # Errors
/// Propagates the missing-feed fixture error.
pub fn pending_page(model: &mut AppModel) -> Result<Req, &'static str> {
    let req = model.request(PendingKind::FeedPage);
    feed_mut(model)?.pending_page = Some(req);
    Ok(req)
}

pub struct RuntimeFixture {
    pub root: tempfile::TempDir,
    pub runtime: lomo_tui::ops::TuiRuntime,
}

impl RuntimeFixture {
    /// # Errors
    /// Propagates fixture, session or expected-view failures.
    pub fn new() -> Result<Self, Box<dyn std::error::Error>> {
        let root = tempfile::tempdir()?;
        let runtime = runtime_at(root.path(), "notes")?;
        Ok(Self { root, runtime })
    }

    /// # Errors
    /// Propagates fixture, session or expected-view failures.
    pub fn seed(&self, count: usize) -> Result<(), Box<dyn std::error::Error>> {
        use std::fmt::Write;
        let mut text = String::new();
        for index in 0..count {
            write!(
                text,
                "- 10:{:02}:{:02}\nneedle {index} 八达岭长城 #reading/book\n\n",
                index / 60,
                index % 60
            )?;
        }
        std::fs::write(self.runtime.workspace.join("2026_09_11.md"), text)?;
        self.runtime.session.rebuild_projection()?;
        Ok(())
    }
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn runtime_at(
    root: &std::path::Path,
    workspace: &str,
) -> Result<lomo_tui::ops::TuiRuntime, TuiError> {
    let paths = lomo_tui::xdg::RuntimePaths {
        config_dir: root.join("config"),
        state_dir: root.join("state"),
        cache_dir: root.join("cache"),
        runtime_dir: root.join("run"),
        capture_dir: root.join("state/capture"),
        exchange_dir: root.join("state/exchange"),
        default_workspace: None,
        home_dir: Some(root.join("home")),
    };
    let config = lomo_tui::config::AppConfig {
        editor: Some(vec!["scripted".to_owned()]),
        player: vec!["xdg-open".to_owned()],
        ..lomo_tui::config::AppConfig::for_workspace(root.join(workspace), "UTC".to_owned())
    };
    // The fixture's explicit "create a library" step: opening must not create.
    std::fs::create_dir_all(&config.workspace).map_err(TuiError::from)?;
    lomo_tui::ops::open_runtime(paths, config)
}

/// Deterministic terminal metrics for image protocol fixtures.
///
/// The upstream query constructor
/// reads real terminal stdio, and `halfblocks()` fixes metrics at 10x20; neither can represent
/// the independent width/height inputs these regression scenarios must control.
#[must_use]
#[expect(
    deprecated,
    reason = "upstream custom font metrics have no non-I/O replacement constructor"
)]
pub fn picker_with_font_size(font: (u16, u16)) -> ratatui_image::picker::Picker {
    ratatui_image::picker::Picker::from_fontsize(font.into())
}

/// A graphics verdict the way `StdioProber` answers on a capable terminal —
/// real font metrics with an explicit protocol — installed directly so tests
/// never touch stdio.
#[must_use]
pub fn ready_graphics(
    protocol: ratatui_image::picker::ProtocolType,
) -> lomo_tui::graphics::GraphicsVerdict {
    let mut picker = picker_with_font_size((8, 16));
    picker.set_protocol_type(protocol);
    lomo_tui::graphics::GraphicsVerdict::Ready(lomo_tui::graphics::SharedPicker::new(picker))
}

/// Returns `true` when `symbol` contains a DEC Sixel DCS introducer (`\x1bP<params>q`),
/// matching both parameterless (`\x1bPq`) and parameterized (`\x1bP9;1;0q`) headers.
#[must_use]
pub fn has_sixel_dcs(symbol: &str) -> bool {
    let mut rest = symbol;
    while let Some((_before, after_esc_p)) = rest.split_once("\x1bP") {
        let trimmed = after_esc_p.trim_start_matches(|ch: char| ch.is_ascii_digit() || ch == ';');
        if trimmed.starts_with('q') {
            return true;
        }
        rest = after_esc_p;
    }
    false
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn run_effect(
    runtime: &lomo_tui::ops::TuiRuntime,
    model: &mut AppModel,
    effect: Option<lomo_tui::effects::Effect>,
) -> Result<(), TuiError> {
    let mut pending = effect;
    let (results, _inbox) = std::sync::mpsc::sync_channel(256);
    let outbox = lomo_tui::executor::Outbox::new(results);
    let token = lomo_tui::model::CancelToken::live();
    while let Some(effect) = pending {
        let reply = lomo_tui::ops::execute(runtime, &effect, &outbox, &token)?;
        pending = lomo_tui::messages::apply_message(model, reply);
    }
    Ok(())
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn command(
    runtime: &lomo_tui::ops::TuiRuntime,
    model: &mut AppModel,
    command: lomo_tui::event::Command,
) -> Result<(), TuiError> {
    let effect = lomo_tui::update::apply_command(model, command);
    run_effect(runtime, model, effect)
}

/// # Errors
/// Propagates fixture, session or expected-view failures.
pub fn body_reply(card: MemoCard) -> Result<lomo_tui::effects::BodyReply, TuiError> {
    let version = card.version();
    if let BodyState::Ready(body) = card.body {
        Ok(lomo_tui::effects::BodyReply {
            version,
            result: Ok(lomo_tui::effects::LoadedBody {
                body,
                attachments: card.attachments,
            }),
        })
    } else {
        Err(TuiError::config("fixture must contain a loaded body"))
    }
}
