#[cfg(test)]
mod tests {
    use std::process::Command;

    use anyhow::{Context, Result, ensure};
    use serde_json::Value;

    #[test]
    fn tui_iteration_plans_host_checks_without_android_tools() -> Result<()> {
        let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
            .args(["dev", "--scope", "lomo-tui", "--plan"])
            .output()?;
        ensure!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        let result: Value = serde_json::from_slice(&output.stdout).context("plan JSON")?;
        ensure!(result.pointer("/status").context("/status")? == "succeeded");
        let plan = result.pointer("/data").context("/data")?;
        let tasks = plan
            .get("tasks")
            .and_then(Value::as_array)
            .context("task array")?;
        ensure!(
            tasks
                .iter()
                .any(|task| task["id"] == "rust-clippy:lomo-tui")
        );
        ensure!(tasks.iter().any(|task| task["id"] == "rust-tests:lomo-tui"));
        ensure!(!tasks.iter().any(|task| {
            task["id"].as_str().is_some_and(|id| {
                id.starts_with("kotlin") || id.starts_with("native") || id == "bindings"
            })
        }));
        ensure!(plan.get("scope").and_then(Value::as_str) == Some("lomo-tui"));
        ensure!(plan.get("complete_worktree").is_some_and(Value::is_boolean));
        Ok(())
    }

    #[test]
    fn unknown_owner_is_not_an_empty_successful_plan() -> Result<()> {
        let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
            .args(["dev", "--scope", "missing-owner", "--plan"])
            .output()?;
        ensure!(!output.status.success());
        ensure!(String::from_utf8_lossy(&output.stderr).contains("unknown verification owner"));
        Ok(())
    }

    #[test]
    fn retired_commands_are_neither_advertised_nor_accepted() -> Result<()> {
        let retired = [
            "ffi-parity",
            "test",
            "tui",
            "mutants",
            "package-linux",
            "check-linux",
            "usecase-reachability",
            "device-smoke",
            "sync-provider-smoke",
        ];
        let help = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
            .arg("help")
            .output()?;
        ensure!(help.status.success());
        let help: Value = serde_json::from_slice(&help.stdout)?;
        let commands = help
            .pointer("/data/commands")
            .context("/data/commands")?
            .as_array()
            .context("command catalog")?;
        for command in retired {
            ensure!(
                !commands.iter().any(|entry| entry["name"] == command),
                "the retired command must not be advertised: {command}"
            );
            let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
                .arg(command)
                .output()?;
            ensure!(
                !output.status.success(),
                "{command} must not remain an accepted command"
            );
            ensure!(
                String::from_utf8_lossy(&output.stderr).contains("unknown xtask command"),
                "{command} must fail closed as unknown"
            );
        }
        Ok(())
    }
}
