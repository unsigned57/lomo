//! Shared pseudo-terminal (`portable-pty`) and virtual terminal screen grid (`vte`) harness.
//!
//! Both `just tuitest` and `just bdd --target tui` run the `lomo-bdd` driver over this harness.

#![deny(unsafe_code)]

use std::{
    io::{Read as _, Write},
    path::Path,
    sync::{Arc, Mutex},
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, anyhow, bail, ensure};
use portable_pty::{CommandBuilder, PtySize, native_pty_system};
use unicode_width::UnicodeWidthChar as _;

/// Standard headless terminal width used by TUI behavior tests.
pub const DEFAULT_PTY_COLS: u16 = 100;
/// Standard headless terminal height used by TUI behavior tests.
pub const DEFAULT_PTY_ROWS: u16 = 36;

/// Spawn configuration for one isolated PTY child process.
pub struct PtySpawnConfig<'a> {
    pub binary: &'a Path,
    pub args: &'a [String],
    pub cwd: &'a Path,
    pub env: &'a [(String, String)],
    pub cols: u16,
    pub rows: u16,
}

/// Live pseudo-terminal session with a background `vte` screen reader that answers DSR/capability
/// probes automatically.
pub struct PtySession {
    _master: Box<dyn portable_pty::MasterPty + Send>,
    child: Box<dyn portable_pty::Child + Send + Sync>,
    writer: Arc<Mutex<Box<dyn Write + Send>>>,
    term: Arc<Mutex<Term>>,
    reader: Option<thread::JoinHandle<Result<()>>>,
}

impl std::fmt::Debug for PtySession {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("PtySession")
            .field("alive", &self.reader.is_some())
            .finish_non_exhaustive()
    }
}

impl PtySession {
    /// Spawns the configured binary inside a fresh pseudo-terminal.
    ///
    /// # Errors
    /// Propagates PTY allocation, spawn, or handle setup failures.
    pub fn spawn(config: &PtySpawnConfig<'_>) -> Result<Self> {
        let pair = native_pty_system()
            .openpty(PtySize {
                rows: config.rows,
                cols: config.cols,
                pixel_width: 0,
                pixel_height: 0,
            })
            .context("openpty failed")?;
        let mut command = CommandBuilder::new(config.binary);
        for arg in config.args {
            command.arg(arg);
        }
        command.cwd(config.cwd);
        for (key, value) in config.env {
            command.env(key, value);
        }
        let mut reader = pair
            .master
            .try_clone_reader()
            .context("failed to clone pty reader")?;
        let writer = Arc::new(Mutex::new(
            pair.master
                .take_writer()
                .context("failed to take pty writer")?,
        ));
        let term = Arc::new(Mutex::new(Term::new(config.cols, config.rows)));
        let sink = Arc::clone(&term);
        let reply_writer = Arc::clone(&writer);
        let child = pair
            .slave
            .spawn_command(command)
            .with_context(|| format!("failed to spawn {} in pty", config.binary.display()))?;
        drop(pair.slave);
        let reader = thread::spawn(move || {
            let mut buf = [0_u8; 8192];
            loop {
                match reader.read(&mut buf) {
                    Ok(0) => return Ok(()),
                    Err(error) if error.kind() == std::io::ErrorKind::Interrupted => {}
                    Err(error) => return Err(error).context("failed to read PTY output"),
                    Ok(count) => {
                        let chunk = buf.get(..count).context("invalid PTY read size")?;
                        let mut locked = sink
                            .lock()
                            .map_err(|error| anyhow!("PTY screen lock poisoned: {error}"))?;
                        let replies = locked.feed(chunk);
                        drop(locked);
                        if !replies.is_empty() {
                            write_pty(&reply_writer, &replies)?;
                        }
                    }
                }
            }
        });

        Ok(Self {
            _master: pair.master,
            child,
            writer,
            term,
            reader: Some(reader),
        })
    }

    /// Writes literal UTF-8 text to the PTY child's stdin.
    ///
    /// # Errors
    /// Propagates PTY write/flush errors.
    pub fn send_text(&mut self, text: &str) -> Result<()> {
        write_pty(&self.writer, text.as_bytes())
    }

    /// Writes raw escape/control bytes to the PTY child's stdin.
    ///
    /// # Errors
    /// Propagates PTY write/flush errors.
    pub fn send_bytes(&mut self, bytes: &[u8]) -> Result<()> {
        write_pty(&self.writer, bytes)
    }

    /// Resolves a named key (`enter`, `esc`, `ctrl+s`, `down`, single ASCII char) and sends it.
    ///
    /// # Errors
    /// Fails on unknown key names or PTY write errors.
    pub fn send_key(&mut self, name: &str) -> Result<()> {
        let bytes = key_bytes(name).with_context(|| format!("unknown PTY key name {name:?}"))?;
        self.send_bytes(&bytes)
    }

    /// Polls until the visible screen grid contains `needle` or `timeout` elapses.
    ///
    /// # Errors
    /// Fails if the process exits prematurely or the deadline expires.
    pub fn wait_for_text(&mut self, needle: &str, timeout: Duration) -> Result<String> {
        self.wait_until(
            timeout,
            |screen| screen.contains(needle),
            &format!("screen to contain {needle:?}"),
        )
    }

    /// Polls until `predicate` holds on the rendered terminal grid or `timeout` elapses.
    ///
    /// # Errors
    /// Fails if the process exits prematurely or the deadline expires.
    pub fn wait_until(
        &mut self,
        timeout: Duration,
        mut predicate: impl FnMut(&str) -> bool,
        description: &str,
    ) -> Result<String> {
        let deadline = Instant::now() + timeout;
        loop {
            let screen = self
                .screen_text()
                .with_context(|| format!("waiting for {description}"))?;
            if predicate(&screen) {
                return Ok(screen);
            }
            ensure!(
                Instant::now() < deadline,
                "timed out waiting for {description}; screen:\n{screen}"
            );
            thread::sleep(Duration::from_millis(40));
        }
    }

    /// Waits for the child process to exit cleanly with status 0.
    ///
    /// # Errors
    /// Fails if the process exits non-zero or does not exit before `timeout`.
    pub fn wait_for_exit(&mut self, timeout: Duration) -> Result<()> {
        let deadline = Instant::now() + timeout;
        loop {
            match self.child.try_wait() {
                Ok(Some(status)) => {
                    ensure!(
                        status.success(),
                        "process exited with {status} (expected clean exit)"
                    );
                    return self.finish_reader();
                }
                Ok(None) if Instant::now() < deadline => {
                    thread::sleep(Duration::from_millis(40));
                }
                Ok(None) => {
                    let screen = self.last_screen()?;
                    bail!("process still running after exit wait; screen:\n{screen}");
                }
                Err(error) => bail!("failed to poll process exit: {error}"),
            }
        }
    }

    /// Reads the live terminal. A cached frame cannot satisfy assertions after a crash.
    ///
    /// # Errors
    /// Propagates reader failures, premature process exit or lost terminal state.
    pub fn screen_text(&mut self) -> Result<String> {
        let screen = self.last_screen()?;
        if let Some(status) = self.child.try_wait().context("poll PTY process")? {
            bail!("PTY process exited ({status}); screen:\n{screen}");
        }
        if self
            .reader
            .as_ref()
            .is_none_or(thread::JoinHandle::is_finished)
        {
            self.finish_reader()?;
            bail!("PTY output closed; screen:\n{screen}");
        }
        Ok(screen)
    }

    /// Captures the last rendered frame for diagnostics even after process exit.
    ///
    /// # Errors
    /// Reports a poisoned screen lock.
    pub fn last_screen(&self) -> Result<String> {
        self.term
            .lock()
            .map(|term| term.screen.text())
            .map_err(|error| anyhow!("PTY screen lock poisoned: {error}"))
    }

    fn finish_reader(&mut self) -> Result<()> {
        if let Some(reader) = self.reader.take() {
            reader
                .join()
                .map_err(|_panic| anyhow!("PTY reader panicked"))??;
        }
        Ok(())
    }

    fn terminate(&mut self) -> Result<()> {
        if self.child.try_wait().context("poll PTY child")?.is_none() {
            self.child.kill().context("stop PTY child")?;
            self.child.wait().context("reap PTY child")?;
        }
        self.finish_reader()
    }
}

impl Drop for PtySession {
    fn drop(&mut self) {
        if let Err(error) = self.terminate() {
            let _logged = writeln!(std::io::stderr(), "PTY cleanup failed: {error:#}");
        }
    }
}

fn write_pty(writer: &Mutex<Box<dyn Write + Send>>, bytes: &[u8]) -> Result<()> {
    let mut guard = writer
        .lock()
        .map_err(|error| anyhow!("pty writer lock poisoned: {error}"))?;
    guard.write_all(bytes).context("pty write failed")?;
    guard.flush().context("pty flush failed")
}

/// Maps a named key (`enter`, `esc`, `tab`, `down`, `ctrl+s`, or single ASCII graphic char)
/// into raw terminal escape bytes.
#[must_use]
pub fn key_bytes(name: &str) -> Option<Vec<u8>> {
    Some(match name {
        "enter" => b"\r".to_vec(),
        "esc" => b"\x1b".to_vec(),
        "tab" => b"\t".to_vec(),
        "backspace" => b"\x7f".to_vec(),
        "up" => b"\x1b[A".to_vec(),
        "down" => b"\x1b[B".to_vec(),
        "right" => b"\x1b[C".to_vec(),
        "left" => b"\x1b[D".to_vec(),
        "home" => b"\x1b[H".to_vec(),
        "end" => b"\x1b[F".to_vec(),
        "pageup" => b"\x1b[5~".to_vec(),
        "pagedown" => b"\x1b[6~".to_vec(),
        "f5" => b"\x1b[15~".to_vec(),
        "space" => b" ".to_vec(),
        _ => {
            if let Some(rest) = name.strip_prefix("ctrl+") {
                return ctrl_byte(rest).map(|byte| vec![byte]);
            }
            let mut chars = name.chars();
            return match (chars.next(), chars.next()) {
                (Some(c), None) if c.is_ascii_graphic() => Some(vec![c as u8]),
                _ => None,
            };
        }
    })
}

fn ctrl_byte(name: &str) -> Option<u8> {
    let mut chars = name.chars();
    match (chars.next(), chars.next()) {
        (Some(c @ 'a'..='z'), None) => Some(c as u8 - b'a' + 1),
        _ => None,
    }
}

struct Term {
    parser: vte::Parser,
    screen: Screen,
}

impl Term {
    fn new(cols: u16, rows: u16) -> Self {
        Self {
            parser: vte::Parser::new(),
            screen: Screen::new(cols as usize, rows as usize),
        }
    }

    fn feed(&mut self, bytes: &[u8]) -> Vec<u8> {
        let Self { parser, screen } = self;
        parser.advance(screen, bytes);
        std::mem::take(&mut screen.terminal_replies)
    }
}

struct Screen {
    cells: Vec<Vec<char>>,
    terminal_replies: Vec<u8>,
    col: usize,
    row: usize,
    saved: (usize, usize),
    scroll_top: usize,
    scroll_bot: usize,
    pending_wrap: bool,
    wraparound: bool,
}

#[expect(
    clippy::indexing_slicing,
    reason = "grid invariants: cells is a fixed cols x rows matrix and every mutation clamps cursor/scroll bounds before indexing"
)]
impl Screen {
    fn new(cols: usize, rows: usize) -> Self {
        Self {
            cells: vec![vec![' '; cols]; rows],
            terminal_replies: Vec::new(),
            col: 0,
            row: 0,
            saved: (0, 0),
            scroll_top: 0,
            scroll_bot: rows - 1,
            pending_wrap: false,
            wraparound: true,
        }
    }

    fn text(&self) -> String {
        self.cells
            .iter()
            .map(|row| {
                row.iter()
                    .copied()
                    .filter(|ch| *ch != '\0')
                    .collect::<String>()
                    .trim_end()
                    .to_owned()
            })
            .collect::<Vec<_>>()
            .join("\n")
    }

    fn put(&mut self, c: char) {
        if self.pending_wrap && self.wraparound {
            self.col = 0;
            self.line_feed();
        }
        self.pending_wrap = false;
        let width = c.width().unwrap_or(1).clamp(1, 2);
        let Some(row) = self.cells.get_mut(self.row) else {
            return;
        };
        if self.col < row.len() {
            row[self.col] = c;
            if width == 2 && self.col + 1 < row.len() {
                row[self.col + 1] = '\0';
            }
        }
        if self.col + width >= self.cells[0].len() {
            self.pending_wrap = true;
            self.col = self.cells[0].len() - 1;
        } else {
            self.col += width;
        }
    }

    fn line_feed(&mut self) {
        if self.row == self.scroll_bot {
            if self.scroll_top < self.cells.len() && self.scroll_bot < self.cells.len() {
                let cols = self.cells[self.scroll_top].len();
                self.cells.remove(self.scroll_top);
                self.cells.insert(self.scroll_bot, vec![' '; cols]);
            }
        } else {
            self.row = (self.row + 1).min(self.cells.len() - 1);
        }
    }

    fn erase_line(&mut self, mode: usize) {
        let Some(row) = self.cells.get_mut(self.row) else {
            return;
        };
        match mode {
            1 => {
                let end = self.col.min(row.len() - 1);
                row[..=end].fill(' ');
            }
            2 => row.fill(' '),
            _ => row[self.col..].fill(' '),
        }
    }

    fn erase_display(&mut self, mode: usize) {
        match mode {
            1 => {
                for r in 0..self.row {
                    self.cells[r].fill(' ');
                }
                self.erase_line(1);
            }
            0 => {
                self.erase_line(0);
                for r in self.row + 1..self.cells.len() {
                    self.cells[r].fill(' ');
                }
            }
            _ => self.cells.iter_mut().for_each(|row| row.fill(' ')),
        }
    }

    fn clamp_cursor(&mut self) {
        let cols = self.cells.first().map_or(0, Vec::len);
        self.row = self.row.min(self.cells.len().saturating_sub(1));
        self.col = self.col.min(cols.saturating_sub(1));
        self.pending_wrap = false;
    }

    fn csi_cursor(&mut self, action: char, arg: &dyn Fn(usize, usize) -> usize) {
        let bottom = self.cells.len().saturating_sub(1);
        let right = self.cells[0].len().saturating_sub(1);
        match action {
            'H' | 'f' => {
                self.row = arg(0, 1).saturating_sub(1);
                self.col = arg(1, 1).saturating_sub(1);
            }
            'A' => self.row = self.row.saturating_sub(arg(0, 1)),
            'B' => self.row = (self.row + arg(0, 1)).min(bottom),
            'C' => self.col = (self.col + arg(0, 1)).min(right),
            'D' => self.col = self.col.saturating_sub(arg(0, 1)),
            'E' => {
                self.row = (self.row + arg(0, 1)).min(bottom);
                self.col = 0;
            }
            'F' => {
                self.row = self.row.saturating_sub(arg(0, 1));
                self.col = 0;
            }
            'G' | '`' => self.col = arg(0, 1).saturating_sub(1).min(right),
            'd' => self.row = arg(0, 1).saturating_sub(1).min(bottom),
            _ => {}
        }
        self.clamp_cursor();
    }

    fn csi_modes(&mut self, params: &vte::Params, enable: bool) {
        for sub in params.iter().flatten() {
            match *sub {
                7 => self.wraparound = enable,
                1049 | 47 | 1048 if !enable => {
                    self.cells.iter_mut().for_each(|r| r.fill(' '));
                }
                _ => {}
            }
        }
    }

    fn csi_scroll(&mut self, up: bool, count: usize) {
        let cols = self.cells[0].len();
        for _ in 0..count {
            if self.scroll_top < self.cells.len() && self.scroll_bot < self.cells.len() {
                if up {
                    self.cells.remove(self.scroll_top);
                    self.cells.insert(self.scroll_bot, vec![' '; cols]);
                } else {
                    self.cells.remove(self.scroll_bot);
                    self.cells.insert(self.scroll_top, vec![' '; cols]);
                }
            }
        }
    }

    fn csi_insert_delete(&mut self, insert: bool, count: usize) {
        let count = count.min(self.scroll_bot - self.row.min(self.scroll_bot) + 1);
        let cols = self.cells[0].len();
        for _ in 0..count {
            if self.row <= self.scroll_bot && self.scroll_bot < self.cells.len() {
                if insert {
                    self.cells.remove(self.scroll_bot);
                    self.cells.insert(self.row, vec![' '; cols]);
                } else {
                    self.cells.remove(self.row);
                    self.cells.insert(self.scroll_bot, vec![' '; cols]);
                }
            }
        }
    }

    fn csi_cells(&mut self, action: char, count: usize) {
        let Some(row) = self.cells.get_mut(self.row) else {
            return;
        };
        let width = row.len();
        let end = (self.col + count).min(width);
        match action {
            'P' => {
                row.drain(self.col..end);
                row.resize(width, ' ');
            }
            'X' => row[self.col..end].fill(' '),
            '@' => {
                for _ in 0..count {
                    if self.col < row.len() {
                        row.insert(self.col, ' ');
                        row.truncate(width);
                    }
                }
            }
            _ => {}
        }
    }
}

#[expect(
    clippy::indexing_slicing,
    reason = "same grid invariants as impl Screen: cursor and scroll bounds are clamped before every index"
)]
impl vte::Perform for Screen {
    fn print(&mut self, c: char) {
        self.put(c);
    }

    fn execute(&mut self, byte: u8) {
        match byte {
            b'\r' => {
                self.col = 0;
                self.pending_wrap = false;
            }
            b'\n' | 0x0b | 0x0c => {
                self.pending_wrap = false;
                self.line_feed();
            }
            0x08 => {
                self.col = self.col.saturating_sub(1);
                self.pending_wrap = false;
            }
            b'\t' => {
                let next = (self.col / 8 + 1) * 8;
                self.col = next.min(self.cells[0].len() - 1);
                self.pending_wrap = false;
            }
            _ => {}
        }
    }

    fn csi_dispatch(
        &mut self,
        params: &vte::Params,
        intermediates: &[u8],
        ignore: bool,
        action: char,
    ) {
        let arg = |index: usize, default: usize| -> usize {
            params
                .iter()
                .nth(index)
                .and_then(|p| p.first().copied())
                .map_or(default, |v| if v == 0 { default } else { v as usize })
        };
        match action {
            'n' if !ignore && intermediates.is_empty() => match arg(0, 0) {
                5 => self.terminal_replies.extend_from_slice(b"\x1b[0n"),
                6 => {
                    let position = format!("\x1b[{};{}R", self.row + 1, self.col + 1);
                    self.terminal_replies.extend_from_slice(position.as_bytes());
                }
                _ => {}
            },
            't' if !ignore && intermediates.is_empty() && arg(0, 0) == 16 => {
                self.terminal_replies.extend_from_slice(b"\x1b[6;720;1000t");
            }
            'H' | 'f' | 'A' | 'B' | 'C' | 'D' | 'E' | 'F' | 'G' | '`' | 'd' => {
                self.csi_cursor(action, &arg);
            }
            'J' => self.erase_display(arg(0, 0)),
            'K' => self.erase_line(arg(0, 0)),
            's' => self.saved = (self.col, self.row),
            'u' => {
                let (col, row) = self.saved;
                self.col = col;
                self.row = row;
                self.clamp_cursor();
            }
            'r' => {
                let bottom = self.cells.len().saturating_sub(1);
                self.scroll_top = arg(0, 1).saturating_sub(1).min(bottom);
                self.scroll_bot = arg(1, self.cells.len()).saturating_sub(1).min(bottom);
                self.col = 0;
                self.row = 0;
                self.pending_wrap = false;
            }
            'h' | 'l' => self.csi_modes(params, action == 'h'),
            'S' | 'T' => self.csi_scroll(action == 'S', arg(0, 1)),
            'L' | 'M' => self.csi_insert_delete(action == 'L', arg(0, 1)),
            'P' | 'X' | '@' => self.csi_cells(action, arg(0, 1)),
            _ => {}
        }
    }

    fn esc_dispatch(&mut self, _intermediates: &[u8], _ignore: bool, byte: u8) {
        match byte {
            b'7' => self.saved = (self.col, self.row),
            b'8' => {
                let (col, row) = self.saved;
                self.col = col;
                self.row = row;
                self.clamp_cursor();
            }
            b'c' => *self = Self::new(self.cells[0].len(), self.cells.len()),
            _ => {}
        }
    }
}
