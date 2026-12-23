#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use std::fs;

    use crate::support::{indexed_store, seed_memo};
    use lomo_store::{Store, fingerprint_content, run_rebuild};
    use lomo_workspace::WorkspaceLayout;
    use tempfile::tempdir;

    #[test]
    fn snapshot_exposes_path_digest_revision_without_second_authority() {
        let temporary = tempdir().expect("temp");
        let root = temporary.path();
        seed_memo(root, "m1", "hello-sync", &[]);
        let store = indexed_store(root);
        let snap = store.snapshot_sync_view().expect("snapshot");
        assert_ne!(snap.workspace_generation, "");
        assert_eq!(snap.entries.len(), 1);
        let entry = snap.entries.first().expect("entry");
        assert_eq!(entry.path, "memos/m1.md");
        assert_eq!(entry.digest, fingerprint_content("hello-sync"));
        assert_eq!(entry.content_revision, 1);
        assert_eq!(entry.memo_id.as_deref(), Some("m1"));
        // Coarse only: no body field on the fact type (compile-time); digest is not full text bulk.
        assert_ne!(entry.digest, "hello-sync");
    }

    #[test]
    fn snapshot_without_generation_fails_closed_without_minting() {
        let temporary = tempdir().expect("temp");
        let root = temporary.path();
        seed_memo(root, "m-nogen", "body", &[]);
        run_rebuild(root, 8).expect("index");
        let store = Store::open(root).expect("open");
        let err = store
            .snapshot_sync_view()
            .expect_err("missing generation must not mint");
        assert_eq!(err.code(), "workspace_generation_missing");
        assert!(
            !WorkspaceLayout::for_workspace(root)
                .expect("workspace layout")
                .generation_record
                .exists(),
            "read-side snapshot must not persist a minted generation"
        );
    }

    #[test]
    fn a_changed_document_cannot_be_advertised_with_its_old_digest() {
        let directory = tempdir().expect("temp");
        let root = directory.path();
        seed_memo(root, "external", "original", &[]);
        let store = indexed_store(root);
        let path = root.join("memos/external.md");
        fs::write(&path, "changed outside the application").expect("external edit");
        let error = store.snapshot_sync_view().expect_err("stale document");
        assert_eq!(error.code(), "sync_snapshot_fingerprint_mismatch");
        assert_eq!(
            fs::read_to_string(path).expect("current body"),
            "changed outside the application"
        );
    }
}
