#[cfg(test)]
mod tests {
    use crate::{TestResult, create, create_request, support::TestWorkspace};
    use lomo_application::{CreateMemoRequest, PinMemoRequest, PinPolicy, UpdateMemoRequest};
    use lomo_core::{ErrorCategory, OperationId};
    use lomo_workspace::MAX_EDITABLE_MEMO_UTF8_CHARS;
    use std::fs;

    #[test]
    fn invalid_creation_time_and_source_version_leave_the_workspace_untouched() {
        for request in [
            CreateMemoRequest {
                time_token: Some("99:99".to_owned()),
                ..create_request("sample").value()
            },
            CreateMemoRequest {
                expected_document_fingerprint: Some("not-a-fingerprint".to_owned()),
                ..create_request("sample").value()
            },
        ] {
            let fixture = TestWorkspace::open("session-validation").value();
            let session = &fixture.session;
            let before = fs::read_dir(&fixture.workspace_path).value().count();
            let Err(error) = session.create_memo(request) else {
                panic!("invalid create succeeded");
            };
            assert_eq!(error.category(), ErrorCategory::Validation);
            assert_eq!(
                fs::read_dir(&fixture.workspace_path).value().count(),
                before
            );
        }
    }

    #[test]
    fn host_constructed_non_positive_pin_cannot_become_a_command() {
        let fixture = TestWorkspace::open("session-validation").value();
        let session = &fixture.session;
        let created = create(&fixture, "sample").value();
        let Err(error) = PinMemoRequest::new(
            OperationId::parse("pin-invalid").value(),
            created.memo_id.clone(),
            PinPolicy::Pinned { at_ms: Some(0) },
        ) else {
            panic!("a non-positive pin timestamp must not become a command");
        };
        assert_eq!(error.category(), ErrorCategory::Validation);
        assert_eq!(
            session
                .get_memo(&created.memo_id)
                .value()
                .map(|memo| memo.summary.is_pinned),
            Some(false)
        );
    }

    #[test]
    fn host_constructed_over_budget_create_is_rejected_before_lock_or_write() {
        let fixture = TestWorkspace::open("session-validation").value();
        let session = &fixture.session;
        let mut request = create_request("sample").value();
        request.content = "x".repeat(MAX_EDITABLE_MEMO_UTF8_CHARS + 1);
        let Err(error) = session.create_memo(request) else {
            panic!("host-constructed over-budget create must be rejected");
        };
        assert_eq!(error.category(), ErrorCategory::ResourceLimit);
        assert_eq!(fs::read_dir(&fixture.workspace_path).value().count(), 0);
    }

    #[test]
    fn host_constructed_malformed_fingerprint_update_is_rejected_without_mutation() {
        let fixture = TestWorkspace::open("session-validation").value();
        let session = &fixture.session;
        let created = create(&fixture, "sample").value();
        let path = fixture.workspace_path.join("2026_11_04.md");
        let original = fs::read(&path).value();
        let request = UpdateMemoRequest {
            operation_id: OperationId::parse("update-invalid").value(),
            version: lomo_application::MemoVersion {
                id: created.memo_id,
                revision: created.commit_result.content_revision,
                fingerprint: "zzzz".to_owned(),
            },
            content: "edited".to_owned(),
            pending_promotes: Vec::new(),
        };
        let Err(error) = session.update_memo(request) else {
            panic!("malformed fingerprint update must be rejected");
        };
        assert_eq!(error.category(), ErrorCategory::Validation);
        assert_eq!(fs::read(&path).value(), original);
    }
}
