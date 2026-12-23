#[cfg(test)]
mod tests {
    use crate::TestResult;
    use crate::{create, support::TestWorkspace};
    use lomo_application::{MemoVersion, RestoreRevisionRequest, UpdateMemoRequest};
    use lomo_core::OperationId;

    #[test]
    fn a_selected_revision_remains_restorable_beyond_the_first_page_and_only_on_its_owner() {
        let workspace = TestWorkspace::open("restore-history").value();
        let session = &workspace.session;
        let sibling = create(&workspace, "sibling").value();
        let original = create(&workspace, "original").value();
        let mut version = MemoVersion::try_from(&original.commit_result).value();
        for index in 0..256 {
            let edit = session
                .update_memo(UpdateMemoRequest {
                    operation_id: OperationId::parse(&format!("edit-{index}")).value(),
                    version,
                    content: format!("revision {index}"),
                    pending_promotes: Vec::new(),
                })
                .value();
            version = MemoVersion::try_from(&edit.commit_result).value();
        }
        session.settle_workspace().value();
        let first = session.list_history(&original.memo_id, None, 256).value();
        let older = session
            .list_history(&original.memo_id, first.next_cursor.as_deref(), 1)
            .value();
        let selected = older
            .items
            .into_iter()
            .next()
            .ok_or("missing original")
            .value();
        assert_eq!(selected.content, "original");
        let other = session
            .get_memo(&sibling.memo_id)
            .value()
            .ok_or("sibling missing")
            .value();
        let rejected = session.restore_revision(RestoreRevisionRequest {
            operation_id: OperationId::parse("wrong-target").value(),
            version: MemoVersion::try_from(&other.summary).value(),
            record_id: selected.record_id.clone(),
        });
        let Err(error) = rejected else {
            panic!("a revision from another memo was accepted");
        };
        assert_eq!(error.code(), "history_revision_missing");
        let request = RestoreRevisionRequest {
            operation_id: OperationId::parse("restore-original").value(),
            version,
            record_id: selected.record_id,
        };
        session.restore_revision(request.clone()).value();
        session.restore_revision(request).value();
        session.settle_workspace().value();
        let restored = session
            .get_memo(&original.memo_id)
            .value()
            .ok_or("original missing")
            .value();
        assert_eq!(restored.body, "original");
        assert_eq!(restored.summary.content_revision, 258);
        assert_eq!(
            session
                .get_memo(&sibling.memo_id)
                .value()
                .ok_or("sibling missing")
                .value()
                .body,
            "sibling"
        );
    }
}
