//! Scope of an object-store provider paired with a text-only Git provider.

use lomo_core::LomoError;
use lomo_workspace::{
    IMAGES_ROOT_NAME, MEDIA_ROOT_NAME, VOICE_ROOT_NAME, layout::is_media_month_partition,
};

use crate::{
    BatchAtomicity, ContentDigest, PreparedRemoteBatch, ProviderNeutralIntent, PublishReceipt,
    RemoteCapabilities, RemoteListingEvidence, RemoteListingStream, RemotePageVisitor,
    RemoteResolvedObject, RemoteSnapshot, RemoteSyncPort, SyncPartition, SyncPath,
    VerifiedRemoteState, VerifyExpectation, error::validation, is_owned_sync_user_path,
};

/// Tests whether a directory belongs to the attachment namespace.
#[must_use]
pub fn is_sync_media_directory(path: &str) -> bool {
    (lomo_workspace::layout::is_layout_year(path)
        || lomo_workspace::layout::is_year_media(path)
        || matches!(
            path.split('/').next(),
            Some(IMAGES_ROOT_NAME | MEDIA_ROOT_NAME | VOICE_ROOT_NAME)
        ))
        && path
            .split('/')
            .all(|segment| !segment.is_empty() && !segment.starts_with('.'))
}

/// Tests whether a file belongs to the attachment lane.
#[must_use]
pub fn is_sync_media_path(path: &str) -> bool {
    path.contains('/') && is_sync_media_directory(path) && is_owned_sync_user_path(path)
}

/// Restricts a `WebDAV` or S3 port to the attachment namespaces.
pub struct MediaSyncPort<'a> {
    remote: &'a dyn RemoteSyncPort,
}

impl<'a> MediaSyncPort<'a> {
    /// # Errors
    /// Fails if the provider cannot apply independently guarded object mutations.
    pub fn new(remote: &'a dyn RemoteSyncPort) -> Result<Self, LomoError> {
        if remote.batch_atomicity() != BatchAtomicity::PerPath {
            return Err(validation(
                "sync_media_provider_invalid",
                "the media lane requires conditional per-object storage",
            ));
        }
        Ok(Self { remote })
    }
}

impl RemoteSyncPort for MediaSyncPort<'_> {
    fn includes_path(&self, path: &str) -> bool {
        is_sync_media_path(path) && self.remote.includes_path(path)
    }

    fn includes_partition(&self, partition: &SyncPartition) -> bool {
        (lomo_workspace::layout::is_layout_year(partition.prefix().trim_end_matches('/'))
            || is_media_month_partition(partition.prefix().trim_end_matches('/')))
            && self.remote.includes_partition(partition)
    }

    fn list_remote(&self) -> Result<RemoteSnapshot, LomoError> {
        let mut snapshot = self.remote.list_remote()?;
        snapshot
            .entries
            .retain(|entry| self.includes_path(entry.path.as_str()));
        Ok(snapshot)
    }

    fn list_remote_pages(&self) -> Result<RemoteListingStream, LomoError> {
        RemoteListingStream::collect(|visit| self.visit_remote_pages(visit))
    }

    fn visit_remote_pages(
        &self,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        self.remote.visit_remote_pages(&mut |mut page| {
            page.retain(|entry| self.includes_path(entry.path.as_str()));
            if !page.is_empty() {
                visit(page)?;
            }
            Ok(())
        })
    }

    fn discover_remote_partitions(&self) -> Result<Vec<SyncPartition>, LomoError> {
        let mut partitions = self.remote.discover_remote_media_partitions()?;
        partitions.retain(|partition| self.includes_partition(partition));
        Ok(partitions)
    }

    fn list_remote_partition_pages(
        &self,
        partition: &SyncPartition,
    ) -> Result<RemoteListingStream, LomoError> {
        RemoteListingStream::collect(|visit| self.visit_remote_partition_pages(partition, visit))
    }

    fn visit_remote_partition_pages(
        &self,
        partition: &SyncPartition,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        if !self.includes_partition(partition) {
            return Err(outside_media_scope());
        }
        self.remote
            .visit_remote_partition_pages(partition, &mut |mut page| {
                if page
                    .iter()
                    .any(|entry| !partition.contains(entry.path.as_str()))
                {
                    return Err(outside_media_scope());
                }
                page.retain(|entry| self.includes_path(entry.path.as_str()));
                if !page.is_empty() {
                    visit(page)?;
                }
                Ok(())
            })
    }

    fn remote_capabilities(&self) -> Result<RemoteCapabilities, LomoError> {
        self.remote.remote_capabilities()
    }

    fn publish(&self, batch: &PreparedRemoteBatch) -> Result<PublishReceipt, LomoError> {
        for intent in &batch.intents {
            let path = match intent {
                ProviderNeutralIntent::EnsurePresent { path, .. }
                | ProviderNeutralIntent::EnsureAbsent { path, .. }
                | ProviderNeutralIntent::PullPresent { path, .. }
                | ProviderNeutralIntent::OpenConflict { path, .. }
                | ProviderNeutralIntent::ReportUnrecognized { path, .. }
                | ProviderNeutralIntent::Hold { path, .. } => path,
            };
            if !self.includes_path(path.as_str()) {
                return Err(outside_media_scope());
            }
        }
        self.remote.publish(batch)
    }

    fn verify(&self, expectations: &[VerifyExpectation]) -> Result<VerifiedRemoteState, LomoError> {
        if expectations
            .iter()
            .any(|entry| !self.includes_path(entry.path.as_str()))
        {
            return Err(outside_media_scope());
        }
        self.remote.verify(expectations)
    }

    fn resolve_remote_object(
        &self,
        path: &SyncPath,
    ) -> Result<Option<RemoteResolvedObject>, LomoError> {
        if !self.includes_path(path.as_str()) {
            return Err(outside_media_scope());
        }
        self.remote.resolve_remote_object(path)
    }

    fn load_object(
        &self,
        path: &SyncPath,
        digest: &ContentDigest,
    ) -> Result<Option<Vec<u8>>, LomoError> {
        if !self.includes_path(path.as_str()) {
            return Err(outside_media_scope());
        }
        self.remote.load_object(path, digest)
    }
}

fn outside_media_scope() -> LomoError {
    validation(
        "sync_media_path_out_of_scope",
        "the object provider only owns attachment paths in this lane",
    )
}
