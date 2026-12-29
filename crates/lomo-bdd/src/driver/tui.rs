//! Black-box TUI driver exercising the real `lomo` binary inside a 100x36 PTY + `vte` screen.
//!
//! Zero dependency on `lomo-tui` source code: communicates solely via terminal keystrokes, an
//! isolated `$EDITOR` helper script, and visible `vte` screen assertions.

use std::{
    fs,
    os::unix::fs::PermissionsExt as _,
    path::{Path, PathBuf},
    thread,
    time::Duration,
};

use anyhow::{Context, Result, bail, ensure};
use lomo_pty_harness::{DEFAULT_PTY_COLS, DEFAULT_PTY_ROWS, PtySession, PtySpawnConfig};
use tempfile::TempDir;

use crate::driver::{ObservedMemo, ObservedTask, SystemDriver, TargetKind};

const WAIT_TIMEOUT: Duration = Duration::from_secs(15);
const EXIT_TIMEOUT: Duration = Duration::from_secs(5);
const SETTLE_MS: u64 = 40;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum TuiSurface {
    AllMemos,
    Search,
    Trash,
    Todo,
    TagFiltered,
}

/// Real PTY driver for the desktop `lomo` TUI binary.
#[derive(Debug)]
pub struct TuiDriver {
    // End the child before removing its working directory.
    session: Option<PtySession>,
    closing_screen: Option<String>,
    _sandbox: TempDir,
    binary: PathBuf,
    home_dir: PathBuf,
    workspace_dir: PathBuf,
    next_edit_file: PathBuf,
    editor_script: PathBuf,
    surface: TuiSurface,
}

impl TuiDriver {
    /// Spawns a fresh isolated `lomo` TUI session and completes the first-run setup wizard.
    ///
    /// # Errors
    /// Fails if the compiled `lomo` binary cannot be located or the TUI fails to start.
    pub fn open_empty() -> Result<Self> {
        let binary = resolve_tui_binary()?;
        let sandbox = tempfile::tempdir().context("create TUI BDD sandbox")?;
        let home_dir = sandbox.path().join("home");
        let workspace_dir = home_dir.join("workspace");
        fs::create_dir_all(home_dir.join(".config"))
            .and_then(|()| fs::create_dir_all(home_dir.join(".cache")))
            .and_then(|()| fs::create_dir_all(home_dir.join(".local/share")))
            .and_then(|()| fs::create_dir_all(home_dir.join(".local/state")))
            .and_then(|()| fs::create_dir_all(home_dir.join(".run")))
            .and_then(|()| fs::create_dir_all(&workspace_dir))
            .with_context(|| format!("create isolated TUI home {}", home_dir.display()))?;

        let next_edit_file = sandbox.path().join("next_edit.txt");
        let editor_script = sandbox.path().join("bdd-editor.sh");
        fs::write(
            &editor_script,
            "#!/bin/sh\nset -eu\ncp \"$LOMO_BDD_NEXT_EDIT_FILE\" \"$1\"\n",
        )
        .context("write TUI BDD external editor helper")?;
        fs::set_permissions(&editor_script, fs::Permissions::from_mode(0o755))
            .context("chmod TUI BDD external editor helper")?;

        let mut driver = Self {
            _sandbox: sandbox,
            binary,
            home_dir,
            workspace_dir,
            next_edit_file,
            editor_script,
            session: None,
            closing_screen: None,
            surface: TuiSurface::AllMemos,
        };
        driver.spawn_process(true)?;
        Ok(driver)
    }

    fn spawn_process(&mut self, first_run: bool) -> Result<()> {
        let env = vec![
            (
                "HOME".to_owned(),
                self.home_dir.to_string_lossy().into_owned(),
            ),
            (
                "XDG_CONFIG_HOME".to_owned(),
                format!("{}/.config", self.home_dir.display()),
            ),
            (
                "XDG_CACHE_HOME".to_owned(),
                format!("{}/.cache", self.home_dir.display()),
            ),
            (
                "XDG_DATA_HOME".to_owned(),
                format!("{}/.local/share", self.home_dir.display()),
            ),
            (
                "XDG_STATE_HOME".to_owned(),
                format!("{}/.local/state", self.home_dir.display()),
            ),
            (
                "XDG_RUNTIME_DIR".to_owned(),
                format!("{}/.run", self.home_dir.display()),
            ),
            ("TERM".to_owned(), "xterm-256color".to_owned()),
            ("LANG".to_owned(), "C.UTF-8".to_owned()),
            (
                "EDITOR".to_owned(),
                self.editor_script.to_string_lossy().into_owned(),
            ),
            (
                "VISUAL".to_owned(),
                self.editor_script.to_string_lossy().into_owned(),
            ),
            (
                "LOMO_BDD_NEXT_EDIT_FILE".to_owned(),
                self.next_edit_file.to_string_lossy().into_owned(),
            ),
            (
                "PATH".to_owned(),
                std::env::var("PATH").context("read PATH for the isolated external editor")?,
            ),
        ];
        let args = vec![self.workspace_dir.to_string_lossy().into_owned()];
        let mut session = PtySession::spawn(&PtySpawnConfig {
            binary: &self.binary,
            args: &args,
            cwd: &self.home_dir,
            env: &env,
            cols: DEFAULT_PTY_COLS,
            rows: DEFAULT_PTY_ROWS,
        })?;
        if first_run {
            session.wait_for_text("First-run setup", WAIT_TIMEOUT)?;
            session.send_key("enter")?;
            session.wait_for_text("Write a thought", WAIT_TIMEOUT)?;
        } else {
            session.wait_until(
                WAIT_TIMEOUT,
                |screen| {
                    !screen.contains("First-run setup")
                        && screen.contains("All memos")
                        && parse_total_count(screen).is_some()
                },
                "reopened TUI feed ready",
            )?;
        }
        settle();
        self.session = Some(session);
        self.surface = TuiSurface::AllMemos;
        Ok(())
    }

    fn pty_mut(&mut self) -> Result<&mut PtySession> {
        self.session.as_mut().context("TUI PTY session is closed")
    }

    fn ensure_browse_all(&mut self) -> Result<()> {
        match self.surface {
            TuiSurface::AllMemos => {}
            TuiSurface::Search => self.clear_search()?,
            TuiSurface::Trash | TuiSurface::Todo => {
                self.pty_mut()?.send_key("esc")?;
                self.pty_mut()?.wait_for_text("All memos", WAIT_TIMEOUT)?;
                settle();
                self.surface = TuiSurface::AllMemos;
            }
            TuiSurface::TagFiltered => {
                self.clear_tag_filter()?;
            }
        }
        Ok(())
    }

    fn enter_view(&mut self, view_name: &str) -> Result<()> {
        self.ensure_browse_all()?;
        self.run_command_palette_action(view_name)?;
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |s| !s.contains("Type to filter") && !s.contains("All memos"),
            &format!("enter {view_name} view"),
        )?;
        settle();
        self.surface = match view_name {
            "Trash" => TuiSurface::Trash,
            "Todo" => TuiSurface::Todo,
            _ => TuiSurface::AllMemos,
        };
        Ok(())
    }

    fn feed_size(&mut self) -> Result<usize> {
        let screen = self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |grid| parse_total_count(grid).is_some(),
            "feed count in the title or search footer",
        )?;
        parse_total_count(&screen).context("missing result count")
    }

    fn selected_memo(&mut self) -> Result<ObservedMemo> {
        let screen = self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |grid| parse_selected_reader_memo(grid).is_some(),
            "selected memo on the feed",
        )?;
        parse_selected_reader_memo(&screen).context("missing selected memo")
    }

    /// Selects the active memo matching `snippet` by stepping through the current list.
    fn select_memo_by_snippet(&mut self, snippet: &str) -> Result<()> {
        let count = self.feed_size()?;
        self.pty_mut()?.send_key("g")?;
        settle();
        for idx in 0..count {
            if self.selected_memo()?.content.contains(snippet) {
                return Ok(());
            }
            if idx + 1 < count {
                self.pty_mut()?.send_key("j")?;
                settle();
            }
        }
        let screen = self.pty_mut()?.screen_text()?;
        bail!("could not select TUI memo matching `{snippet}`; screen:\n{screen}");
    }

    /// Walks visible items on the current feed screen (`All memos`, search results, or `Trash`).
    fn read_feed_memos(&mut self) -> Result<Vec<ObservedMemo>> {
        let count = self.feed_size()?;
        if count == 0 {
            return Ok(Vec::new());
        }
        if self.surface == TuiSurface::Search {
            // While search input has focus, Up/Down navigates results without leaving Search mode.
            let mut results = Vec::with_capacity(count);
            for idx in 0..count {
                results.push(self.selected_memo()?);
                if idx + 1 < count {
                    self.pty_mut()?.send_key("down")?;
                    settle();
                }
            }
            for _ in 1..count {
                self.pty_mut()?.send_key("up")?;
                settle();
            }
            return Ok(results);
        }
        self.pty_mut()?.send_key("g")?;
        settle();
        let mut results = Vec::with_capacity(count);
        for idx in 0..count {
            results.push(self.selected_memo()?);
            if idx + 1 < count {
                self.pty_mut()?.send_key("j")?;
                settle();
            }
        }
        Ok(results)
    }

    fn run_palette_action(&mut self, action_label: &str) -> Result<()> {
        self.choose_palette_entry(".", "Memo actions", action_label)
    }

    fn run_command_palette_action(&mut self, action_label: &str) -> Result<()> {
        self.choose_palette_entry(":", "Commands", action_label)
    }

    fn choose_palette_entry(&mut self, key: &str, title: &str, action_label: &str) -> Result<()> {
        self.pty_mut()?.send_text(key)?;
        self.pty_mut()?
            .wait_for_text(&format!("╭ {title}"), WAIT_TIMEOUT)?;
        self.pty_mut()?.send_text(action_label)?;
        self.pty_mut()?.wait_for_text(action_label, WAIT_TIMEOUT)?;
        settle();
        for _ in 0..8 {
            let screen = self.pty_mut()?.screen_text()?;
            if selected_palette_entry(&screen, title).as_deref() == Some(action_label) {
                self.pty_mut()?.send_key("enter")?;
                settle();
                return Ok(());
            }
            self.pty_mut()?.send_key("down")?;
            settle();
        }
        bail!("could not select {action_label} in the {title} palette")
    }
}

impl SystemDriver for TuiDriver {
    fn target_kind(&self) -> TargetKind {
        TargetKind::Tui
    }

    fn create_memo(&mut self, content: &str) -> Result<()> {
        self.ensure_browse_all()?;
        let before_count = self.feed_size()?;
        self.pty_mut()?.send_text("n")?;
        self.pty_mut()?.wait_for_text("New memo", WAIT_TIMEOUT)?;
        let lines: Vec<&str> = content.split('\n').collect();
        for (idx, line) in lines.iter().enumerate() {
            if !line.is_empty() {
                self.pty_mut()?.send_text(line)?;
            }
            if idx + 1 < lines.len() {
                self.pty_mut()?.send_key("enter")?;
            }
        }
        settle();
        self.pty_mut()?.send_key("ctrl+s")?;
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |screen| parse_total_count(screen) == Some(before_count + 1),
            "new memo counted in feed",
        )?;
        settle();
        Ok(())
    }

    fn edit_memo(&mut self, original_snippet: &str, new_content: &str) -> Result<()> {
        self.ensure_browse_all()?;
        fs::write(&self.next_edit_file, new_content).context("stage external editor content")?;
        self.select_memo_by_snippet(original_snippet)?;
        self.run_palette_action("Edit externally")?;
        self.pty_mut()?.wait_for_text(new_content, WAIT_TIMEOUT)?;
        settle();
        Ok(())
    }

    fn pin_memo(&mut self, snippet: &str, pinned: bool) -> Result<()> {
        self.ensure_browse_all()?;
        self.select_memo_by_snippet(snippet)?;
        let action = if pinned { "Pin" } else { "Unpin" };
        self.run_palette_action(action)?;
        let receipt = if pinned { "Pinned" } else { "Unpinned" };
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |screen| {
                screen
                    .trim_end()
                    .lines()
                    .next_back()
                    .is_some_and(|line| line.trim() == receipt)
            },
            &format!("{receipt} in the status row"),
        )?;
        // Pinning reorders the feed. Explicitly locate this note at its new position.
        self.select_memo_by_snippet(snippet)?;
        let card = self.selected_memo()?;
        ensure!(
            card.pinned == pinned,
            "expected `{snippet}` pinned={pinned}, observed {card:?}"
        );
        Ok(())
    }

    fn delete_memo(&mut self, snippet: &str) -> Result<()> {
        self.ensure_browse_all()?;
        let before_count = self.feed_size()?;
        self.select_memo_by_snippet(snippet)?;
        self.pty_mut()?.send_text("d")?;
        self.pty_mut()?
            .wait_for_text("Move this memo to the trash?", WAIT_TIMEOUT)?;
        self.pty_mut()?.send_key("enter")?;
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |screen| parse_total_count(screen) == before_count.checked_sub(1),
            "deleted memo no longer counted",
        )?;
        settle();
        Ok(())
    }

    fn restore_memo_from_trash(&mut self, snippet: &str) -> Result<()> {
        self.enter_view("Trash")?;
        self.pty_mut()?.wait_for_text(snippet, WAIT_TIMEOUT)?;
        self.select_memo_by_snippet(snippet)?;
        self.run_palette_action("Restore")?;
        self.pty_mut()?
            .wait_for_text("Restore this memo", WAIT_TIMEOUT)?;
        self.pty_mut()?.send_key("enter")?;
        settle();
        self.ensure_browse_all()?;
        self.pty_mut()?.wait_for_text(snippet, WAIT_TIMEOUT)?;
        Ok(())
    }

    fn empty_trash(&mut self) -> Result<u64> {
        self.enter_view("Trash")?;
        let before_count = self.feed_size()?;
        if before_count == 0 {
            self.ensure_browse_all()?;
            return Ok(0);
        }
        self.run_palette_action("Empty trash")?;
        self.pty_mut()?
            .wait_for_text("Delete every memo in the trash permanently?", WAIT_TIMEOUT)?;
        self.pty_mut()?.send_key("enter")?;
        self.pty_mut()?
            .wait_for_text("Trash is empty", WAIT_TIMEOUT)?;
        settle();
        self.ensure_browse_all()?;
        Ok(u64::try_from(before_count)?)
    }

    fn list_visible_memos(&mut self) -> Result<Vec<ObservedMemo>> {
        if !matches!(self.surface, TuiSurface::Search | TuiSurface::TagFiltered) {
            self.ensure_browse_all()?;
        }
        self.read_feed_memos()
    }

    fn list_trash_memos(&mut self) -> Result<Vec<ObservedMemo>> {
        self.enter_view("Trash")?;
        let memos = self.read_feed_memos()?;
        self.ensure_browse_all()?;
        Ok(memos)
    }

    fn search_memos(&mut self, query: &str) -> Result<Vec<ObservedMemo>> {
        self.ensure_browse_all()?;
        self.pty_mut()?.send_key("/")?;
        self.pty_mut()?
            .wait_for_text("type to search", WAIT_TIMEOUT)?;
        self.surface = TuiSurface::Search;
        self.pty_mut()?.send_text(query)?;
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |screen| parse_total_count(screen).is_some(),
            &format!("settled search results for `{query}`"),
        )?;
        settle();
        self.read_feed_memos()
    }

    fn fuzzy_search_memos(&mut self, _query: &str) -> Result<Vec<ObservedMemo>> {
        bail!("fuzzy Pinyin search is a @core / @android scenario")
    }

    fn visit_surface_and_return(&mut self, surface: &str) -> Result<()> {
        match surface {
            "settings" => self.visit_settings_and_return(),
            "trash" => {
                self.enter_view("Trash")?;
                self.ensure_browse_all()
            }
            other => bail!("surface `{other}` navigation is an @android UI scenario"),
        }
    }

    fn clear_search(&mut self) -> Result<()> {
        if self.surface == TuiSurface::Search {
            self.pty_mut()?.send_key("esc")?;
            settle();
            self.pty_mut()?.send_key("esc")?;
            self.pty_mut()?.wait_for_text("All memos", WAIT_TIMEOUT)?;
            settle();
            self.surface = TuiSurface::AllMemos;
        }
        Ok(())
    }

    fn filter_by_tag(&mut self, tag: &str) -> Result<Vec<ObservedMemo>> {
        self.ensure_browse_all()?;
        let normalized = tag.trim_start_matches('#');
        self.run_command_palette_action("Filter by tag")?;
        self.pty_mut()?
            .wait_for_text("Filter by tag", WAIT_TIMEOUT)?;
        self.pty_mut()?.send_text(normalized)?;
        settle();
        self.pty_mut()?.send_key("enter")?;
        let chip = format!("#{normalized}");
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |screen| !screen.contains("Filter by tag") && screen.contains(&chip),
            &format!("tag filter `{chip}` applied"),
        )?;
        settle();
        self.surface = TuiSurface::TagFiltered;
        self.read_feed_memos()
    }

    fn clear_tag_filter(&mut self) -> Result<()> {
        if self.surface == TuiSurface::TagFiltered {
            self.run_command_palette_action("Clear filters")?;
            self.pty_mut()?.wait_for_text("All memos", WAIT_TIMEOUT)?;
            settle();
            self.surface = TuiSurface::AllMemos;
        }
        Ok(())
    }

    fn restore_previous_revision(&mut self, _snippet: &str) -> Result<()> {
        bail!("version history restoration is a @core / @android scenario")
    }

    fn visit_settings_and_return(&mut self) -> Result<()> {
        self.enter_view("Settings")?;
        self.pty_mut()?.wait_for_text("Settings", WAIT_TIMEOUT)?;
        self.pty_mut()?.send_key("esc")?;
        self.pty_mut()?.wait_for_text("All memos", WAIT_TIMEOUT)?;
        settle();
        self.surface = TuiSurface::AllMemos;
        Ok(())
    }

    fn statistics_active_memo_count(&mut self) -> Result<usize> {
        self.enter_view("Statistics")?;
        let screen = self.pty_mut()?.wait_for_text("Memos:", WAIT_TIMEOUT)?;
        let count = parse_tui_stats_memo_count(&screen)
            .with_context(|| format!("could not parse `Memos:` count from TUI stats:\n{screen}"))?;
        self.pty_mut()?.send_key("esc")?;
        self.pty_mut()?.wait_for_text("All memos", WAIT_TIMEOUT)?;
        settle();
        self.surface = TuiSurface::AllMemos;
        Ok(count)
    }

    fn open_search_and_leave_with_back(
        &mut self,
        _query: &str,
        _use_toolbar_back: bool,
    ) -> Result<()> {
        bail!("search back navigation is an @android UI scenario")
    }

    fn list_tasks(&mut self) -> Result<Vec<ObservedTask>> {
        self.enter_view("Todo")?;
        let screen = self.pty_mut()?.screen_text()?;
        let tasks = todo_rows(&screen).map(|(_, task)| task).collect();
        self.ensure_browse_all()?;
        Ok(tasks)
    }

    fn toggle_task(&mut self, task_text: &str) -> Result<()> {
        self.enter_view("Todo")?;
        let screen = self.pty_mut()?.wait_for_text(task_text, WAIT_TIMEOUT)?;
        let rows: Vec<_> = todo_rows(&screen).collect();
        let selected = rows
            .iter()
            .position(|(selected, _)| *selected)
            .context("no selected task in Todo")?;
        let mut matching = rows
            .iter()
            .enumerate()
            .filter(|(_, (_, task))| task.text.contains(task_text));
        let (target, (_, task)) = matching.next().context("task missing from Todo")?;
        ensure!(matching.next().is_none(), "ambiguous task: {task_text}");
        let direction = if selected < target { "down" } else { "up" };
        for _ in 0..selected.abs_diff(target) {
            self.pty_mut()?.send_key(direction)?;
        }
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |grid| todo_rows(grid).any(|(active, row)| active && &row == task),
            &format!("selected task `{task_text}`"),
        )?;
        self.pty_mut()?.send_key("enter")?;
        self.pty_mut()?.wait_until(
            WAIT_TIMEOUT,
            |grid| todo_rows(grid).any(|(_, row)| row.text == task.text && row.done != task.done),
            &format!("toggled task `{task_text}`"),
        )?;
        self.ensure_browse_all()?;
        Ok(())
    }

    fn reopen(&mut self) -> Result<()> {
        self.finish_scenario()?;
        self.spawn_process(false)
    }

    fn finish_scenario(&mut self) -> Result<()> {
        self.ensure_browse_all()?;
        // Leaving the alternate screen erases the grid even on a failed exit.
        self.closing_screen = Some(self.pty_mut()?.screen_text()?);
        let session = self.pty_mut()?;
        session.send_key("q")?;
        session.wait_for_exit(EXIT_TIMEOUT)?;
        self.session.take();
        self.closing_screen = None;
        Ok(())
    }

    fn workspace_markdown_concat(&self) -> Result<String> {
        let mut files = Vec::new();
        collect_markdown_files(&self.workspace_dir, &mut files)?;
        files.sort();
        let mut combined = String::new();
        for file in files {
            let text =
                fs::read_to_string(&file).with_context(|| format!("read {}", file.display()))?;
            combined.push_str(&text);
            combined.push('\n');
        }
        Ok(combined)
    }

    fn dump_diagnostics(&mut self, dir: &Path) -> Result<()> {
        let mut screen = self.session.as_ref().map_or_else(
            || Ok("PTY session had not started".to_owned()),
            PtySession::last_screen,
        )?;
        if let Some(before) = &self.closing_screen {
            screen = format!("Before quit:\n{before}\nAfter quit:\n{screen}");
        }
        fs::write(dir.join("failed_screen.txt"), screen).context("write TUI screen diagnostics")?;
        let markdown = self
            .workspace_markdown_concat()
            .unwrap_or_else(|error| format!("<markdown diagnostics unavailable: {error}>"));
        fs::write(dir.join("workspace_markdown.txt"), markdown)
            .context("write TUI markdown diagnostics")?;
        Ok(())
    }
}

fn settle() {
    thread::sleep(Duration::from_millis(SETTLE_MS));
}

fn resolve_tui_binary() -> Result<PathBuf> {
    if let Some(explicit) = std::env::var_os("LOMO_BDD_TUI_BINARY")
        && !explicit.is_empty()
    {
        let path = PathBuf::from(explicit);
        ensure!(
            path.is_file(),
            "LOMO_BDD_TUI_BINARY does not exist: {}",
            path.display()
        );
        return Ok(path);
    }
    let repo_root = Path::new(env!("CARGO_MANIFEST_DIR")).join("../..");
    let default_path = repo_root
        .join("target/lomo/artifacts/tui/debug")
        .join(format!("lomo{}", std::env::consts::EXE_SUFFIX));
    ensure!(
        default_path.is_file(),
        "TUI binary missing at {}; run `just build tui` or `just bdd --target tui`",
        default_path.display()
    );
    Ok(default_path)
}

// Read results from the actual title or search footer. Note text may contain any UI label.
fn parse_total_count(screen: &str) -> Option<usize> {
    let line = screen.lines().map(str::trim).find(|line| {
        line.starts_with("All memos  ·") || line.starts_with("Trash  ·") || line.starts_with("╰ ")
    })?;
    if line.contains("loading…") || line.contains("failed:") {
        return None;
    }
    let mut words = line.split_whitespace().peekable();
    while let Some(token) = words.next() {
        // The PTY may still be transmitting this frame. Only a complete numeric
        // label is an observation, and the wait fails with the grid if none arrives.
        if words.peek() == Some(&"total")
            && let Ok(count) = token.parse()
        {
            return Some(count);
        }
        if token == "of"
            && let Ok(count) = words.next()?.parse()
        {
            return Some(count);
        }
    }
    None
}

fn parse_selected_reader_memo(screen: &str) -> Option<ObservedMemo> {
    let mut rows = screen
        .lines()
        .filter_map(|line| line.trim_start().strip_prefix("▎ "));
    let header = rows.next()?;
    let content = rows
        .map(str::trim)
        .filter(|row| !row.is_empty())
        .collect::<Vec<_>>()
        .join(" ");
    Some(ObservedMemo {
        content,
        pinned: header.starts_with("◆ "),
    })
}

/// Extracts the currently highlighted row inside the `╭ Commands ──╮` palette overlay.
fn selected_palette_entry(screen: &str, title: &str) -> Option<String> {
    let border = format!("╭ {title}");
    let mut inside_palette = false;
    for line in screen.lines() {
        if line.contains(&border) {
            inside_palette = true;
            continue;
        }
        if inside_palette {
            if line.contains("╰─") {
                break;
            }
            if let Some((_, row)) = line.split_once("│▎ ")
                && let Some((label_and_shortcut, _)) = row.split_once('│')
            {
                // The optional shortcut is right-aligned across the palette's gutter.
                return Some(label_and_shortcut.split("  ").next()?.trim().to_owned());
            }
        }
    }
    None
}

fn parse_tui_stats_memo_count(screen: &str) -> Option<usize> {
    for line in screen.lines() {
        if let Some((_, rest)) = line.split_once("Memos:") {
            let token = rest.split_whitespace().next()?;
            if let Ok(value) = token.parse::<usize>() {
                return Some(value);
            }
        }
    }
    None
}

fn todo_rows(screen: &str) -> impl Iterator<Item = (bool, ObservedTask)> {
    screen.lines().filter_map(|line| {
        let line = line.trim_start();
        let selected = line.starts_with("▎ ");
        let row = line.strip_prefix("▎ ").unwrap_or(line);
        let (marker, content) = row.split_once(' ')?;
        let done = match marker {
            "□" => false,
            "✓" => true,
            _ => return None,
        };
        let (text, _) = content.rsplit_once("  ")?;
        Some((
            selected,
            ObservedTask {
                text: text.trim().to_owned(),
                done,
            },
        ))
    })
}

fn collect_markdown_files(dir: &Path, out: &mut Vec<PathBuf>) -> Result<()> {
    if !dir.exists() {
        return Ok(());
    }
    for entry in fs::read_dir(dir).with_context(|| format!("read {}", dir.display()))? {
        let path = entry?.path();
        if path
            .file_name()
            .is_some_and(|name| name == ".trash" || name == ".lomo")
        {
            continue;
        }
        if path.is_dir() {
            collect_markdown_files(&path, out)?;
        } else if path
            .extension()
            .and_then(|ext| ext.to_str())
            .is_some_and(|ext| ext.eq_ignore_ascii_case("md"))
        {
            out.push(path);
        }
    }
    Ok(())
}
