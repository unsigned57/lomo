#[cfg(test)]
mod tests {
    use std::process::Command;

    use anyhow::{Result, ensure};

    #[test]
    fn invalid_arguments_fail_before_device_work() -> Result<()> {
        for argument in ["--bogus-flag", "--avd", "specs/nonexistent.feature"] {
            let output = Command::new(env!("CARGO_BIN_EXE_lomo-xtask"))
                .args(["uitest", argument])
                .output()?;
            ensure!(!output.status.success());
            ensure!(String::from_utf8(output.stderr)?.contains(argument));
        }
        Ok(())
    }

    #[cfg(unix)]
    #[test]
    fn two_transports_must_prove_distinct_android_identities() -> Result<()> {
        use lomo_webdriver::verify_device_pair;
        use std::{fs, os::unix::fs::PermissionsExt as _};

        let folder = tempfile::tempdir()?;
        let adb = folder.path().join("adb");
        fs::write(
            &adb,
            r#"#!/bin/sh
set -eu
test "$1" = -s
device=$2
shift 2
test "$*" = 'shell settings get secure android_id'
case "$device" in
    first) echo 0123ABCD ;;
    alias) echo 123abcd ;;
    second) echo abcd1234 ;;
    unavailable) echo null ;;
    *) exit 1 ;;
esac
"#,
        )?;
        fs::set_permissions(&adb, fs::Permissions::from_mode(0o700))?;
        for peer in ["", "first", "alias", "unavailable", "offline"] {
            ensure!(
                verify_device_pair(&adb, "first", peer).is_err(),
                "accepted peer {peer}"
            );
        }
        verify_device_pair(&adb, "first", "second")
    }
}
