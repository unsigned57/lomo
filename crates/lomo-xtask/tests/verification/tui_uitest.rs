#[cfg(test)]
mod tests {
    use std::process::Command;

    use anyhow::{Result, ensure};

    #[test]
    fn invalid_arguments_fail_before_pty_work() -> Result<()> {
        for argument in ["--bogus-flag", "specs/nonexistent.feature"] {
            let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
                .args(["tuitest", argument])
                .output()?;
            ensure!(!output.status.success());
            ensure!(String::from_utf8(output.stderr)?.contains(argument));
        }
        Ok(())
    }
}
