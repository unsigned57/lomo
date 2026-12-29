use std::sync::Arc;

use lomo_tui::error::TuiError;
use lomo_tui::model::{AppModel, BodyState, FeedState, LoadStatus, MemoCard, View};
use lomo_workspace::MemoId;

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
    std::fs::create_dir_all(&config.workspace).map_err(TuiError::from)?;
    lomo_tui::ops::open_runtime(paths, config)
}

/// Deterministic terminal metrics for image protocol fixtures.
#[must_use]
#[expect(
    deprecated,
    reason = "upstream custom font metrics have no non-I/O replacement constructor"
)]
pub fn picker_with_font_size(font: (u16, u16)) -> ratatui_image::picker::Picker {
    ratatui_image::picker::Picker::from_fontsize(font.into())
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
