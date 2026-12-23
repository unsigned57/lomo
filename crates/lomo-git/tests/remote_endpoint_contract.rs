//! SCP forms without userinfo must be rejected by both precheck and endpoint parsing.

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "adversarial probes fail closed on missing facts"
)]
mod tests {
    use lomo_git::{GitEndpoint, GitLocalMode, validate_git_remote_url};

    fn endpoint_parse(url: &str) -> Result<GitEndpoint, lomo_core::LomoError> {
        GitEndpoint::parse(
            url,
            "main",
            GitLocalMode::AppPrivateBareMirror {
                mirror_dir: std::path::PathBuf::from("/nonexistent-mirror"),
            },
        )
    }

    #[test]
    fn remote_validation_and_connection_agree_on_rejected_authorities() {
        let rejected: &[(&str, &str)] = &[
            // Scheme aliases and case variants — https/file only, compared exactly.
            (
                "git+ssh://example.com/org/repo.git",
                "git_scheme_unsupported",
            ),
            ("ssh://example.com/org/repo.git", "git_ssh_not_supported"),
            ("SSH://example.com/org/repo.git", "git_scheme_unsupported"),
            ("HTTPS://example.com/org/repo.git", "git_scheme_unsupported"),
            ("ftp://example.com/org/repo.git", "git_scheme_unsupported"),
            // Userinfo in any form — including non-`git` users and percent-encoded payloads.
            (
                "https://alice@example.com/org/repo.git",
                "git_url_userinfo_rejected",
            ),
            (
                "https://alice:p%40ss%2Fword@example.com/org/repo.git",
                "git_url_userinfo_rejected",
            ),
            // SCP family beyond the covered trio: bare `git@host`, empty-path `host:` /
            // `user@host:`, and a whitespace-wrapped ssh:// (trimmed before checks).
            ("git@example.com", "git_ssh_not_supported"),
            ("example.com:org/repo.git", "git_ssh_not_supported"),
            ("example.com:2222/org/repo.git", "git_ssh_not_supported"),
            ("example.com:", "git_ssh_not_supported"),
            ("alice@example.com:", "git_ssh_not_supported"),
            (
                "  ssh://example.com/org/repo.git  ",
                "git_ssh_not_supported",
            ),
            // A Windows-style `C:` drive path is still `authority:path` — rejected as SCP,
            // matching the Android-only product surface.
            ("C:\\workspace\\repo", "git_ssh_not_supported"),
        ];
        for (url, expected_code) in rejected {
            let Err(err) = validate_git_remote_url(url) else {
                panic!("{url:?} passed url validation")
            };
            assert_eq!(
                err.code(),
                *expected_code,
                "{url:?} rejected with the wrong failure class"
            );
            let Err(err) = endpoint_parse(url) else {
                panic!("{url:?} passed GitEndpoint::parse")
            };
            assert_eq!(err.code(), *expected_code, "{url:?} parse mismatch");
        }

        // Controls that must keep working: https, file, and a plain absolute path.
        validate_git_remote_url("https://example.com/org/repo.git").expect("https ok");
        validate_git_remote_url("file:///srv/git/remote.git").expect("file scheme ok");
        validate_git_remote_url("/srv/git/remote.git").expect("plain path ok");
    }
}
