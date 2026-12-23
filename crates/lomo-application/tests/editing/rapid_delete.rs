#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract fixture failures must stop the test"
)]
mod tests {
    use crate::support::TestWorkspace;
    use lomo_application::{DeleteMemoRequest, UpdateMemoRequest};
    use lomo_core::OperationId;
    use std::fs;

    fn setup_test_context() -> TestWorkspace {
        TestWorkspace::open("test-notes-root").expect("open direct workspace")
    }

    #[test]
    fn consecutive_sibling_deletes_use_the_original_visible_baseline() {
        let ctx = setup_test_context();
        let first = crate::create(&ctx, "first").expect("seed memo");
        let second = crate::create(&ctx, "second").expect("seed memo");
        let baseline = second.commit_result.file_fingerprint;
        for (operation, id) in [
            ("delete-first", first.memo_id),
            ("delete-second", second.memo_id),
        ] {
            ctx.session
                .delete_memo(DeleteMemoRequest {
                    operation_id: OperationId::parse(operation).expect("op"),
                    version: lomo_application::MemoVersion {
                        id: id.clone(),
                        revision: first.commit_result.content_revision,
                        fingerprint: baseline.clone(),
                    },
                    trashed_at_ms: None,
                })
                .expect("unchanged sibling must be deletable");
            ctx.session
                .settle_workspace()
                .expect("committed writes converge");
            assert!(ctx.session.get_memo(&id).expect("read").is_none());
        }
    }

    #[test]
    fn changed_target_rejects_the_original_baseline() {
        let ctx = setup_test_context();
        let target = crate::create(&ctx, "target").expect("seed memo");
        let baseline = target.commit_result.file_fingerprint;
        ctx.session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("update-target").expect("op"),
                version: lomo_application::MemoVersion {
                    id: target.memo_id.clone(),
                    revision: target.commit_result.content_revision,
                    fingerprint: baseline.clone(),
                },
                content: "changed".to_owned(),
                pending_promotes: Vec::new(),
            })
            .expect("update");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let error = ctx
            .session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("delete-target").expect("op"),
                version: lomo_application::MemoVersion {
                    id: target.memo_id.clone(),
                    revision: target.commit_result.content_revision,
                    fingerprint: baseline,
                },
                trashed_at_ms: None,
            })
            .expect_err("target changed");
        assert_eq!(error.code(), "stale_document_baseline");
        assert_eq!(
            ctx.session
                .get_memo(&target.memo_id)
                .expect("read")
                .expect("active")
                .body,
            "changed"
        );
    }

    #[test]
    fn external_changes_after_a_sibling_write_are_rejected() {
        let ctx = setup_test_context();
        let target = crate::create(&ctx, "target").expect("seed memo");
        crate::create(&ctx, "sibling").expect("seed memo");
        let path = ctx.workspace_path.join("2026_11_04.md");
        let changed = fs::read_to_string(&path)
            .expect("read")
            .replace("target", "external");
        fs::write(&path, &changed).expect("external write");
        let error = ctx
            .session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("delete-external").expect("op"),
                version: lomo_application::MemoVersion::try_from(&target.commit_result)
                    .expect("version"),
                trashed_at_ms: None,
            })
            .expect_err("external edit");
        assert_eq!(error.code(), "stale_document_baseline");
        assert_eq!(fs::read_to_string(path).expect("read"), changed);
    }
}
