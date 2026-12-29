#[cfg(test)]
mod tests {
    use lomo_pty_harness::key_bytes;

    #[test]
    fn named_keys_emit_terminal_protocol_bytes_without_ambiguous_chords() {
        assert_eq!(key_bytes("ctrl+s").as_deref(), Some(b"\x13".as_slice()));
        assert_eq!(key_bytes("down").as_deref(), Some(b"\x1b[B".as_slice()));
        assert_eq!(key_bytes("ctrl+ss"), None);
    }

    #[cfg(unix)]
    #[test]
    fn screen_follows_interactive_unicode_input_and_discards_erased_content() -> anyhow::Result<()>
    {
        use lomo_pty_harness::{DEFAULT_PTY_COLS, DEFAULT_PTY_ROWS, PtySession, PtySpawnConfig};
        use std::{path::Path, time::Duration};

        let mut terminal = PtySession::spawn(&PtySpawnConfig {
            binary: Path::new("/bin/sh"),
            args: &[
                "-c".to_owned(),
                r#"printf 'ready'; read -r note; printf '\033[2J\033[Hsaved %s' "$note"; read -r finish"#.to_owned(),
            ],
            cwd: &std::env::temp_dir(),
            env: &[],
            rows: DEFAULT_PTY_ROWS,
            cols: DEFAULT_PTY_COLS,
        })?;
        let timeout = Duration::from_secs(5);
        terminal.wait_for_text("ready", timeout)?;
        terminal.send_text("笔记 🌿")?;
        terminal.send_key("enter")?;
        let screen = terminal.wait_for_text("saved 笔记 🌿", timeout)?;
        anyhow::ensure!(!screen.contains("ready"), "stale screen after erase");
        terminal.send_key("enter")?;
        terminal.wait_for_exit(timeout)
    }

    #[cfg(unix)]
    #[test]
    fn a_failed_process_cannot_pass_a_later_assertion_with_its_last_frame() -> anyhow::Result<()> {
        use lomo_pty_harness::{DEFAULT_PTY_COLS, DEFAULT_PTY_ROWS, PtySession, PtySpawnConfig};
        use std::{path::Path, time::Duration};

        let mut terminal = PtySession::spawn(&PtySpawnConfig {
            binary: Path::new("/bin/sh"),
            args: &[
                "-c".to_owned(),
                "printf ready; read -r finish; exit 7".to_owned(),
            ],
            cwd: &std::env::temp_dir(),
            env: &[],
            rows: DEFAULT_PTY_ROWS,
            cols: DEFAULT_PTY_COLS,
        })?;
        let timeout = Duration::from_secs(5);
        terminal.wait_for_text("ready", timeout)?;
        terminal.send_key("enter")?;
        anyhow::ensure!(terminal.wait_for_exit(timeout).is_err());
        anyhow::ensure!(
            terminal.wait_for_text("ready", timeout).is_err(),
            "accepted stale PTY output"
        );
        Ok(())
    }
}
