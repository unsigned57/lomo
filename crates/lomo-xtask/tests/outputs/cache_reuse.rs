#[cfg(test)]
mod tests {
    use std::{path::Path, process::Command};

    use anyhow::{Context, Result, bail, ensure};

    #[test]
    fn standard_cache_environment_and_shared_build_override_are_preserved() -> Result<()> {
        let fixture = Path::new("/tmp/lomo-cache-reuse-contract");
        let mut command = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"));
        command
            .args(["cache", "paths"])
            .env("HOME", fixture.join("home"))
            .env("XDG_CACHE_HOME", fixture.join("xdg-cache"))
            .env("XDG_DATA_HOME", fixture.join("xdg-data"))
            .env("XDG_CONFIG_HOME", fixture.join("xdg-config"))
            .env("ANDROID_USER_HOME", fixture.join("android"))
            .env("KOTLIN_CLI_BOOTSTRAP_CACHE_DIR", fixture.join("kotlin-cli"))
            .env("GRADLE_USER_HOME", fixture.join("gradle"))
            .env("CARGO_TARGET_DIR", fixture.join("cargo-target"))
            .env("LOMO_GENERATED_ROOT", fixture.join("generated"))
            .env("LOMO_KOTLIN_BUILD_DIR", fixture.join("kotlin-build"));

        let output = command.output().context("run lomo-xtask cache paths")?;
        if !output.status.success() {
            bail!(
                "cache path resolution failed: {}",
                String::from_utf8_lossy(&output.stderr)
            );
        }
        let document: serde_json::Value = serde_json::from_slice(&output.stdout)?;
        ensure!(document.pointer("/status").context("/status")? == "succeeded");

        for expected in [
            "home=/tmp/lomo-cache-reuse-contract/home",
            "xdg_cache=/tmp/lomo-cache-reuse-contract/xdg-cache",
            "xdg_data=/tmp/lomo-cache-reuse-contract/xdg-data",
            "xdg_config=/tmp/lomo-cache-reuse-contract/xdg-config",
            "android_user_home=/tmp/lomo-cache-reuse-contract/android",
            "kotlin_cli_cache=/tmp/lomo-cache-reuse-contract/kotlin-cli",
            "gradle_user_home=/tmp/lomo-cache-reuse-contract/gradle",
            "cargo_target=/tmp/lomo-cache-reuse-contract/cargo-target",
            "lomo_output=/tmp/lomo-cache-reuse-contract/generated",
            "kotlin_build=/tmp/lomo-cache-reuse-contract/kotlin-build",
        ] {
            let (name, path) = expected.split_once('=').context("path expectation")?;
            ensure!(
                document
                    .pointer("/data/paths")
                    .context("paths")?
                    .get(name)
                    .context("named path")?
                    == path,
                "missing {expected}"
            );
        }
        Ok(())
    }
}
