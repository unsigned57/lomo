//! Real public synchronization cycles against independent loopback provider fixtures.

use std::{collections::BTreeMap, sync::Arc};

use anyhow::{Context, Result, anyhow, bail, ensure};
use lomo_application::WorkspaceSession;
use lomo_sync::{
    ContentDigest, LocalPathEntry, LocalSnapshot, LocalSyncPort, SyncBackendConfig, SyncPath,
    SyncPaths, run_composed_sync_cycle_with_local_port,
};
use lomo_sync_fixture::{
    DAV_PASSWORD, DAV_USERNAME, HttpSyncFixture, S3_ACCESS_KEY_ID, S3_BUCKET, S3_REGION,
    S3_SECRET_ACCESS_KEY,
};

use super::{CoreDriver, SyncOutcome};

impl CoreDriver {
    pub(super) fn remote_server(&self) -> Result<&RemoteSyncContext> {
        self.remote
            .as_ref()
            .context("remote sync server is not configured")
    }

    pub(super) fn sync_paths(&self) -> SyncPaths {
        let mut paths = SyncPaths::for_control_root(&self.config.state_dir);
        paths.workspace_root.clone_from(&self.workspace_path);
        paths
    }
}

struct SessionLocalSyncPort {
    snapshot: LocalSnapshot,
}

impl SessionLocalSyncPort {
    fn capture(session: &WorkspaceSession) -> Result<Self> {
        let sync_snap = session
            .snapshot_sync_documents()
            .map_err(|error| anyhow!("snapshot sync documents: {error}"))?;
        let mut entries = Vec::with_capacity(sync_snap.documents.len());
        for doc in sync_snap.documents {
            let path = SyncPath::parse(doc.path.as_str())
                .map_err(|error| anyhow!("parse sync path `{}`: {error}", doc.path.as_str()))?;
            let digest = ContentDigest::parse(doc.fingerprint.as_str())
                .map_err(|error| anyhow!("parse sync digest: {error}"))?;
            entries.push(LocalPathEntry { path, digest });
        }
        Ok(Self {
            snapshot: LocalSnapshot {
                entries,
                workspace_generation: Some(sync_snap.generation.as_str().to_owned()),
            },
        })
    }
}

impl LocalSyncPort for SessionLocalSyncPort {
    fn snapshot(&self) -> Result<LocalSnapshot, lomo_application::LomoError> {
        Ok(self.snapshot.clone())
    }
}

pub(super) struct RemoteSyncContext {
    pub(super) server: HttpSyncFixture,
    config: SyncBackendConfig,
    secret: &'static [u8],
}

impl RemoteSyncContext {
    pub(super) fn start(provider: &str) -> Result<Self> {
        let server = HttpSyncFixture::start()?;
        let remote_dataset_id = "bdd-dataset".to_owned();
        let (config, secret) = match provider {
            "WebDAV" => (
                SyncBackendConfig::WebDav {
                    endpoint_url: server.webdav_url(),
                    username: DAV_USERNAME.to_owned(),
                    remote_dataset_id,
                },
                DAV_PASSWORD,
            ),
            "S3" => (
                SyncBackendConfig::S3 {
                    endpoint_url: server.s3_endpoint_url(),
                    access_key_id: S3_ACCESS_KEY_ID.to_owned(),
                    bucket: S3_BUCKET.to_owned(),
                    region: S3_REGION.to_owned(),
                    prefix: String::new(),
                    remote_dataset_id,
                },
                S3_SECRET_ACCESS_KEY,
            ),
            _ => bail!("unsupported HTTP sync provider: {provider}"),
        };
        Ok(Self {
            server,
            config,
            secret: secret.as_bytes(),
        })
    }

    fn documents(&self) -> Result<BTreeMap<String, Arc<[u8]>>> {
        match &self.config {
            SyncBackendConfig::WebDav { .. } => Ok(self.server.webdav_files()),
            SyncBackendConfig::S3 { .. } => Ok(self.server.s3_files()),
            SyncBackendConfig::Git { .. } => bail!("Git requires the native composition root"),
        }
    }

    pub(super) fn list_paths(&self) -> Result<Vec<String>> {
        Ok(self.documents()?.into_keys().collect())
    }

    pub(super) fn read_document(&self, path: &str) -> Result<Option<String>> {
        self.documents()?
            .get(path)
            .map(|body| {
                Ok(std::str::from_utf8(body)
                    .context("remote document is not valid UTF-8")?
                    .to_owned())
            })
            .transpose()
    }

    pub(super) fn write_document(&self, path: &str, content: &str) -> Result<()> {
        let path = SyncPath::parse(path)?;
        let decoded = content.replace("\\n", "\n");
        let etag = match &self.config {
            SyncBackendConfig::WebDav { .. } => {
                self.server.webdav_write(path.as_str(), decoded.as_bytes())
            }
            SyncBackendConfig::S3 { .. } => self.server.s3_write(path.as_str(), decoded.as_bytes()),
            SyncBackendConfig::Git { .. } => bail!("Git requires the native composition root"),
        };
        ensure!(!etag.is_empty(), "remote write returned an empty validator");
        Ok(())
    }

    fn request_counts(&self) -> Result<(u64, u64)> {
        self.server.check_health()?;
        let mut deletes = 0;
        let mut unavailable = 0;
        for (route, count) in self.server.stats().by_route {
            if route.starts_with("DELETE ") {
                deletes += count;
            }
            if route.ends_with(" unavailable") {
                unavailable += count;
            }
        }
        Ok((deletes, unavailable))
    }

    pub(super) fn sync(
        &self,
        session: &WorkspaceSession,
        paths: &SyncPaths,
    ) -> Result<SyncOutcome> {
        let local_port = SessionLocalSyncPort::capture(session)?;
        let (delete_count, unavailable_count) = self.request_counts()?;
        // Blocking HTTP owns its runtime. Keep it outside the async scenario runner.
        let summary = std::thread::scope(|scope| {
            scope
                .spawn(|| {
                    run_composed_sync_cycle_with_local_port(
                        paths,
                        &self.config,
                        &local_port,
                        Some(self.secret),
                        true,
                    )
                })
                .join()
        })
        .map_err(|_panic| anyhow!("sync cycle worker thread panicked"))?;
        let (deletes, unavailable) = self.request_counts()?;
        if let Err(error) = &summary
            && error.category() == lomo_application::ErrorCategory::Network
        {
            ensure!(
                unavailable > unavailable_count,
                "network failure did not reach the simulated service outage: {error}"
            );
        }
        let summary = summary?;
        Ok(SyncOutcome {
            ensure_present_count: summary.ensure_present_count,
            ensure_absent_count: summary.ensure_absent_count,
            delete_requests: deletes
                .checked_sub(delete_count)
                .context("server counters regressed")?,
            pull_present_count: summary.pull_present_count,
            open_conflict_count: summary.open_conflict_count,
            open_conflict_paths: summary.open_conflict_paths,
            baseline_advanced: summary.baseline_advanced,
        })
    }
}
