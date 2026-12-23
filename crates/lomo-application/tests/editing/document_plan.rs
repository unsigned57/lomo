#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed on missing facts"
)]
mod tests {
    use crate::support::TestWorkspace;

    use lomo_application::{CreateMemoRequest, UpdateMemoRequest};
    use lomo_core::{OperationId, RelativeWorkspacePath};
    use lomo_store::ControlStore;
    use lomo_workspace::{MemoId, MemoIdentityMap, SourceFingerprint, WorkspaceRootId};

    fn open_session() -> TestWorkspace {
        TestWorkspace::open("notes").expect("open direct workspace")
    }

    const DOCUMENT: &str = "2026_09_12.md";

    fn create_memo(ctx: &TestWorkspace, operation: &str, content: &str) -> MemoId {
        let committed = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse(operation).expect("op"),
                relative_path: Some(RelativeWorkspacePath::parse(DOCUMENT).expect("path")),
                time_token: Some("12:00:00".to_owned()),
                content: content.to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        committed.memo_id
    }

    /// Reads the durable identity record once every committed transaction converged.
    fn identity_record(ctx: &TestWorkspace) -> MemoIdentityMap {
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        let control = ControlStore::open(&ctx.config.state_dir).expect("open control store");
        control
            .get_identity_map_for_path(WorkspaceRootId::Notes, DOCUMENT)
            .expect("query identity map")
            .expect("durable identity map")
    }

    fn binding<'a>(map: &'a MemoIdentityMap, memo_id: &MemoId) -> &'a lomo_workspace::MemoBinding {
        map.bindings()
            .iter()
            .find(|binding| binding.memo_id() == memo_id)
            .expect("binding must exist")
    }

    /// One memo update must commit the identity record with sibling fingerprints carried —
    /// the durable evidence proves the host document was billed at block granularity, not
    /// re-fingerprinted wholesale.
    #[test]
    fn single_memo_update_carries_sibling_block_fingerprints_in_the_durable_record() {
        let ctx = open_session();
        let memo_a = create_memo(&ctx, "mk-a", "alpha body");
        let memo_b = create_memo(&ctx, "mk-b", "beta body");
        let memo_c = create_memo(&ctx, "mk-c", "gamma body");
        let before = identity_record(&ctx);
        assert_eq!(
            before.memo_ids(),
            vec![memo_a.clone(), memo_b.clone(), memo_c.clone()]
        );

        let snapshot = ctx.session.get_memo(&memo_b).expect("get").expect("memo");
        ctx.session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("upd-b").expect("op"),
                version: lomo_application::MemoVersion::try_from(&snapshot.summary)
                    .expect("version"),
                content: "beta rewritten".to_owned(),
                pending_promotes: Vec::new(),
            })
            .expect("update");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");

        let after = identity_record(&ctx);
        assert_eq!(
            after.memo_ids(),
            vec![memo_a.clone(), memo_b.clone(), memo_c.clone()],
            "the memo-level patch must not disturb the binding order"
        );
        assert!(after.conflicts().is_empty(), "no conflict evidence");
        assert!(after.unbound().is_empty(), "no unbound blocks");

        let new_version = SourceFingerprint::parse(
            &ctx.session
                .get_memo(&memo_a)
                .expect("get")
                .expect("memo")
                .summary
                .file_fingerprint,
        )
        .expect("new host version");
        for sibling_id in [&memo_a, &memo_c] {
            let carried = binding(&after, sibling_id);
            assert_eq!(
                carried.block_fingerprint(),
                binding(&before, sibling_id).block_fingerprint(),
                "a byte-identical sibling carries its previous block fingerprint"
            );
            assert_eq!(
                carried.locator().fingerprint(),
                &new_version,
                "the sibling locator still advances to the new host version"
            );
        }
        assert_ne!(
            binding(&after, &memo_b).block_fingerprint(),
            binding(&before, &memo_b).block_fingerprint(),
            "only the patched block's fingerprint actually changed"
        );
    }
}
