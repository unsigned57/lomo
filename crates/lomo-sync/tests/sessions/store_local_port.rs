#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use lomo_store::{Store, fingerprint_content, run_rebuild};
    use lomo_sync::{
        BaselineHead, LocalSnapshot, SessionKind, SnapshotCompleteness, TombstoneSet, plan_intents,
    };
    use tempfile::tempdir;

    fn seed_indexed(root: &std::path::Path, memo_id: &str, body: &str) -> Store {
        let dir = root.join("memos");
        std::fs::create_dir_all(&dir).expect("memos");
        std::fs::write(dir.join(format!("{memo_id}.md")), body).expect("write memo");
        lomo_workspace::load_or_mint_workspace_generation(root).expect("workspace generation");
        run_rebuild(root, 8).expect("index seed markdown");
        Store::open(root).expect("open indexed store")
    }

    #[test]
    fn store_snapshot_bridges_into_planner_local_port() {
        let temporary = tempdir().expect("temp");
        let root = temporary.path();
        let store = seed_indexed(root, "bridge", "bridge-body");
        let snap = store.snapshot_sync_view().expect("snap");
        let local = LocalSnapshot::from_store_snapshot(
            &snap.workspace_generation,
            snap.entries
                .iter()
                .map(|e| (e.path.clone(), e.digest.clone())),
        )
        .expect("port");
        assert_eq!(local.entries.len(), 1);
        let entry = local.entries.first().expect("entry");
        assert_eq!(entry.path.as_str(), "memos/bridge.md");
        assert_eq!(entry.digest.as_str(), fingerprint_content("bridge-body"));
        assert_eq!(
            local.workspace_generation.as_deref(),
            Some(snap.workspace_generation.as_str())
        );

        let remote = lomo_sync::RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new())
            .expect("remote");
        let batch = plan_intents(
            SessionKind::FirstTakeover,
            &local,
            &remote,
            &BaselineHead::empty(),
            &TombstoneSet::empty(),
        )
        .expect("plan");
        assert_eq!(batch.ensure_absent_count(), 0);
        assert!(batch.ensure_present_count() >= 1);
    }

    /// Given a new indexed workspace, connecting S3 before any cycle must not require
    /// session.rec or create one. A corrupt existing session remains an error.
    #[test]
    fn s3_connection_before_first_cycle_does_not_require_or_create_session() {
        let temporary = tempdir().expect("temp");
        let root = temporary.path();
        let _store = seed_indexed(root, "probe", "probe-body");
        let paths = lomo_sync::SyncPaths::for_control_root(root);
        let config = lomo_sync::SyncBackendConfig::S3 {
            endpoint_url: "http://127.0.0.1:9".into(),
            access_key_id: "fixture-access".into(),
            bucket: "fixture-bucket".into(),
            prefix: String::new(),
            region: "us-east-1".into(),
            remote_dataset_id: "probe-dataset".into(),
        };
        let remote =
            lomo_sync::connect_sync_remote_port(root, &paths, &config, Some(b"fixture-secret"))
                .expect("construct S3 before first cycle");
        assert!(
            !paths.session.exists(),
            "probe construction must not mint a session"
        );
        assert!(
            remote
                .remote_capabilities()
                .expect("capabilities")
                .conditional_write
        );
        std::fs::write(&paths.session, b"corrupt-session").expect("corrupt existing session");
        let error =
            lomo_sync::connect_sync_remote_port(root, &paths, &config, Some(b"fixture-secret"))
                .err()
                .expect("corrupt session must remain rejected");
        assert_ne!(error.code(), "sync_record_open_failed");
    }
}
