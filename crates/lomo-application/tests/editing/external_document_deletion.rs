#[cfg(test)]
#[expect(clippy::expect_used, reason = "fixture failures stop the regression")]
mod tests {
    use crate::support::TestWorkspace;
    use lomo_application::{CreateMemoRequest, WorkspaceSession};
    use lomo_core::{OperationId, RelativeWorkspacePath};
    use lomo_store::ControlStore;
    use lomo_workspace::WorkspaceRootId;
    use std::fs;

    fn setup_test_context() -> TestWorkspace {
        TestWorkspace::open("test-notes-root").expect("open direct workspace")
    }

    #[test]
    fn reopening_after_external_deletion_allows_same_day_creation() {
        for reopen in [true, false] {
            let ctx = setup_test_context();
            let state_dir = ctx.config.state_dir.clone();
            let first = crate::create(&ctx, "before-external-deletion").expect("seed memo");
            fs::remove_file(ctx.workspace_path.join("2026_11_04.md")).expect("external removal");
            let session = if reopen {
                drop(ctx.session);
                WorkspaceSession::open(ctx.config, ctx.executor).expect("reopen")
            } else {
                ctx.session
            };
            let created = session
                .create_memo(CreateMemoRequest {
                    operation_id: OperationId::parse("after-external-deletion").expect("operation"),
                    relative_path: Some(
                        RelativeWorkspacePath::parse("2026_11_04.md").expect("path"),
                    ),
                    time_token: Some("11:00:00".to_owned()),
                    content: "after-external-deletion".to_owned(),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: Vec::new(),
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                })
                .expect("new memo after external removal");
            session
                .settle_workspace()
                .expect("settle recreated document");
            assert!(
                session
                    .get_memo(&first.memo_id)
                    .expect("retired projection lookup")
                    .is_none(),
                "verified source absence must retire its previous projected rows before publication"
            );
            session
                .rebuild_projection()
                .expect("reconcile recreated document");
            assert_ne!(created.memo_id, first.memo_id);
            let bytes =
                fs::read_to_string(ctx.workspace_path.join("2026_11_04.md")).expect("document");
            assert!(bytes.contains("after-external-deletion"));
            assert!(!bytes.contains("before-external-deletion"));
            let control = ControlStore::open(&state_dir).expect("open control store");
            let map = control
                .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_11_04.md")
                .expect("query identity map")
                .expect("identity map");
            assert!(map.retired_ids().contains(&first.memo_id));
            let failure = session
                .update_memo(lomo_application::UpdateMemoRequest {
                    operation_id: OperationId::parse("update-removed-id").expect("operation"),
                    version: lomo_application::MemoVersion::try_from(&first.commit_result)
                        .expect("version"),
                    content: "must not return".to_owned(),
                    pending_promotes: Vec::new(),
                })
                .expect_err("removed identity stays absent");
            assert_eq!(failure.code(), "memo_not_found");
            assert_eq!(
                fs::read_to_string(ctx.workspace_path.join("2026_11_04.md")).expect("document"),
                bytes
            );
        }
    }
}
