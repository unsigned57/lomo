#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "feasibility contract harness fails closed with panics on missing probe facts"
)]
mod tests {
    use std::path::Path;

    use lomo_feasibility::{RedactionError, redact_sensitive_text, relative_path_for_report};

    #[test]
    fn redacts_credentials_paths_and_bodies() {
        let input = "password=super-secret token=abcdefghijklmnopqrstuvwxyz012345 /home/ephemeral/Projects/lomo/app/src memo_body=hello-world";
        let redacted = redact_sensitive_text(input);
        assert!(!redacted.contains("super-secret"));
        assert!(!redacted.contains("abcdefghijklmnopqrstuvwxyz012345"));
        assert!(!redacted.contains("/home/ephemeral"));
        assert!(!redacted.contains("hello-world"));
        assert!(redacted.contains("[REDACTED_SECRET]"));
        assert!(redacted.contains("[REDACTED_PATH]"));
        assert!(redacted.contains("[REDACTED_BODY]"));
    }

    #[test]
    fn relative_path_conversion_stays_inside_repository() {
        let root = Path::new("/repo");
        let inside = Path::new("/repo/fixtures/markdown/lomo-basic.md");
        assert_eq!(
            relative_path_for_report(root, inside).expect("inside path"),
            "fixtures/markdown/lomo-basic.md"
        );
        let outside = Path::new("/tmp/outside.md");
        assert_eq!(
            relative_path_for_report(root, outside),
            Err(RedactionError::PathEscapesRepository)
        );
    }
}
