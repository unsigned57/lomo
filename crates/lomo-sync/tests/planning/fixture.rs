use crate::remote::FakeRemotePort;
use lomo_core::LomoError;
use lomo_sync::{
    LocalSnapshot, PublishReceipt, RemoteSnapshot, RemoteSyncPort, SnapshotCompleteness,
    SyncBackendConfig, SyncCyclePlanSummary, SyncPaths, VerifiedRemoteState,
    run_composed_sync_cycle_with_local_port, run_composed_sync_cycle_with_ports,
};
use std::path::Path;

pub fn git_config(dataset: &str) -> SyncBackendConfig {
    SyncBackendConfig::Git {
        remote_url: "local.git".to_owned(),
        username: String::new(),
        branch: "main".to_owned(),
        author_name: "Test".to_owned(),
        author_email: "test@example.org".to_owned(),
        include_small_media: false,
        remote_dataset_id: dataset.to_owned(),
    }
}

fn local(root: &Path) -> Result<LocalSnapshot, LomoError> {
    let facts = lomo_store::Store::open_projection(root)?.snapshot_sync_view()?;
    LocalSnapshot::from_store_snapshot(
        &facts.workspace_generation,
        facts
            .entries
            .into_iter()
            .map(|entry| (entry.path, entry.digest)),
    )
}

pub fn cycle(
    root: &Path,
    config: &SyncBackendConfig,
    secret: Option<&[u8]>,
    apply: bool,
) -> Result<SyncCyclePlanSummary, LomoError> {
    if matches!(config, SyncBackendConfig::Git { .. }) {
        let remote = FakeRemotePort::new(
            RemoteSnapshot::new(SnapshotCompleteness::Complete, Vec::new())?,
            PublishReceipt {
                path_results: Vec::new(),
            },
            VerifiedRemoteState {
                results: Vec::new(),
            },
        );
        cycle_with_remote(root, config, &remote, apply)
    } else {
        run_composed_sync_cycle_with_local_port(
            &SyncPaths::for_control_root(root),
            config,
            &local(root)?,
            secret,
            apply,
        )
    }
}

pub fn cycle_with_remote(
    root: &Path,
    config: &SyncBackendConfig,
    remote: &dyn RemoteSyncPort,
    apply: bool,
) -> Result<SyncCyclePlanSummary, LomoError> {
    run_composed_sync_cycle_with_ports(
        &SyncPaths::for_control_root(root),
        config,
        &local(root)?,
        remote,
        apply,
    )
}
