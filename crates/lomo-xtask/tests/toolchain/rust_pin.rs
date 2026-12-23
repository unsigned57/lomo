#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed on missing pin facts"
)]
mod tests {
    use lomo_xtask::{parse_channel, replace_toml_assignment};

    #[test]
    fn parse_rejects_floating_channels() {
        for name in ["stable", "nightly", "beta", "nightly-2026-01-01"] {
            assert!(parse_channel(name).is_err(), "{name}");
        }
    }

    #[test]
    fn parse_accepts_minor_and_patch() {
        let minor = parse_channel("1.96").expect("minor");
        assert_eq!(minor.channel, "1.96");
        assert_eq!(minor.msrv, "1.96");
        let patch = parse_channel("1.96.1").expect("patch");
        assert_eq!(patch.channel, "1.96.1");
        assert_eq!(patch.msrv, "1.96");
    }

    #[test]
    fn rustc_line_matches_minor_pin() {
        let pin = parse_channel("1.96").expect("minor pin");
        assert!(pin.matches_rustc_version_line("rustc 1.96.1 (31fca3adb 2026-06-26)"));
        assert!(!pin.matches_rustc_version_line("rustc 1.97.0 (deadbeef 2026-07-01)"));
    }

    #[test]
    fn replace_toml_channel() {
        let text = "[toolchain]\nchannel = \"1.96\"\nprofile = \"minimal\"\n";
        let next =
            replace_toml_assignment(text, &["toolchain", "channel"], "1.97").expect("rewrite");
        assert!(next.contains("channel = \"1.97\""));
        assert!(next.contains("profile = \"minimal\""));
    }

    #[test]
    fn replace_ignores_comment_decoys() {
        let text = "# channel = \"0.0\"\n[toolchain]\nchannel = \"1.96\"\nprofile = \"minimal\"\n";
        let next =
            replace_toml_assignment(text, &["toolchain", "channel"], "1.97").expect("rewrite");
        assert!(
            next.lines().any(|line| line == "channel = \"1.97\""),
            "the real assignment must be rewritten, not the comment: {next}"
        );
        assert!(next.contains("# channel = \"0.0\""));
    }

    #[test]
    fn replace_ignores_assignments_in_other_tables() {
        let text = "[decoy]\nchannel = \"0.0\"\n\n[toolchain]\nchannel = \"1.96\"\n";
        let next =
            replace_toml_assignment(text, &["toolchain", "channel"], "1.97").expect("rewrite");
        assert!(
            next.contains("[toolchain]\nchannel = \"1.97\""),
            "the decoy must not absorb the rewrite: {next}"
        );
    }

    #[test]
    fn replace_preserves_trailing_comments() {
        let text = "[toolchain]\nchannel = \"1.96\" # keep me\nprofile = \"minimal\"\n";
        let next =
            replace_toml_assignment(text, &["toolchain", "channel"], "1.97").expect("rewrite");
        assert!(next.contains("# keep me"), "comment dropped: {next}");
    }

    #[test]
    fn replace_nested_workspace_rust_version() {
        let text = "[workspace]\nmembers = [\"crates/*\"]\n\n[workspace.package]\nrust-version = \"1.96\"\n";
        let next = replace_toml_assignment(text, &["workspace", "package", "rust-version"], "1.97")
            .expect("rewrite");
        assert!(next.contains("rust-version = \"1.97\""));
        assert!(next.contains("members = [\"crates/*\"]"));
    }

    #[test]
    fn replace_rejects_missing_and_non_string_assignments() {
        replace_toml_assignment(
            "[toolchain]\nprofile = \"minimal\"\n",
            &["toolchain", "channel"],
            "1.97",
        )
        .expect_err("a missing key must not materialize");
        replace_toml_assignment(
            "[toolchain]\nchannel = 1.96\n",
            &["toolchain", "channel"],
            "1.97",
        )
        .expect_err("a non-string value must fail closed");
        replace_toml_assignment(
            "[workspace]\nmembers = []\n",
            &["workspace", "package", "rust-version"],
            "1.97",
        )
        .expect_err("a missing nested table must not materialize");
    }
}
