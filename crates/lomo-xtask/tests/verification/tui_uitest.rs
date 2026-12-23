#[cfg(test)]
mod tests {
    use std::{fs, process::Command};

    use anyhow::{Result, ensure};
    use lomo_xtask::{TUI_UITEST_FLOW_DIR, repository_root, tui_flows};

    #[test]
    fn shipped_tui_flows_parse_with_the_pty_runner() -> Result<()> {
        ensure!(!tui_flows(&repository_root()?, &[])?.is_empty());
        Ok(())
    }

    #[test]
    fn the_selected_flow_must_be_valid_before_a_build_or_terminal_session_starts() -> Result<()> {
        let root = tempfile::tempdir()?;
        let dir = root.path().join(TUI_UITEST_FLOW_DIR);
        fs::create_dir_all(&dir)?;
        let valid = dir.join("write.yaml");
        fs::write(
            &valid,
            "steps:\n  - key: ctrl+s\n  - send: hello\n  - expect_exit: true\n",
        )?;
        let bad = dir.join("bad.yaml");
        for input in [
            "steps: []",
            "steps: [oops]",
            "steps: [{typo: 1}]",
            "steps: [{key: ctrl+typo}]",
            "steps: [{send: hi, key: esc}]",
        ] {
            fs::write(&bad, input)?;
            ensure!(tui_flows(root.path(), &[]).is_err(), "accepted {input}");
            ensure!(
                tui_flows(root.path(), &["bad".to_owned()]).is_err(),
                "selected {input}"
            );
        }
        let absolute = valid.to_string_lossy();
        for name in [
            "write",
            "write.yaml",
            "apps/tui/uitest/flows/write",
            "apps/tui/uitest/flows/write.yaml",
            &absolute,
        ] {
            let selected = tui_flows(root.path(), &[name.to_owned()])?;
            ensure!(matches!(selected.as_slice(), [flow] if flow.name == "write"));
        }
        Ok(())
    }

    #[test]
    fn invalid_arguments_fail_before_pty_work() -> Result<()> {
        for argument in ["--bogus-flag", "bogus-flow"] {
            let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
                .args(["tuitest", argument])
                .output()?;
            ensure!(!output.status.success());
            ensure!(String::from_utf8(output.stderr)?.contains(argument));
        }
        Ok(())
    }
}
