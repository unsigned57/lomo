//! Fake-friendly local and remote ports for hermetic state-machine tests (P5-03/P5-04).
//!
//! Production provider adapters (`WebDAV` / S3 / Git) live in later packages. Durable user-document
//! writes belong to `lomo-application::WorkspaceSession` at the host/FFI edge. This module only
//! bridges coarse snapshot facts into the planner and never writes user Markdown/media.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Mutex;

use sha2::{Digest, Sha256};

use crate::error::validation;
use crate::limits::MAX_ACTION_PAGE_ITEMS;
use crate::pipeline::{
    BatchAtomicity, ContentDigest, PreparedRemoteBatch, ProviderNeutralIntent, PublishReceipt,
    RemotePathEntry, RemoteSnapshot, SnapshotCompleteness, SyncPath, VerifiedRemoteState,
    VerifyExpectation,
};
use lomo_core::LomoError;
use lomo_store::{SyncLocalInventory, SyncStateStore};
use lomo_workspace::WorkspaceGenerationId;

use crate::{SyncPartition, SyncPaths};

/// Local workspace facts visible to the planner (path + digest only; no full-byte load).
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct LocalPathEntry {
    pub path: SyncPath,
    pub digest: ContentDigest,
}

/// Snapshot of local sync-relevant paths.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct LocalSnapshot {
    pub entries: Vec<LocalPathEntry>,
    /// Durable workspace generation fence when the local owner supplies one.
    pub workspace_generation: Option<String>,
}

/// Capability facts a remote can honour for conditional mutations (never secrets).
///
/// Probed adapters (`WebDAV` `OPTIONS`/`PROPFIND`) report discovered facts; protocol-static
/// adapters (S3, Git) report the wire contract they exercise. The cycle refuses conditional
/// writes/deletes the remote cannot honour — server leniency is never a substitute.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
#[expect(
    clippy::struct_excessive_bools,
    reason = "RemoteCapabilities is a flat capability bitset from OPTIONS/PROPFIND; flags are independent"
)]
pub struct RemoteCapabilities {
    /// Remote honours conditional write preconditions (`If-None-Match`/`If-Match`/ref CAS).
    pub conditional_write: bool,
    /// Remote honours conditional delete preconditions.
    pub conditional_delete: bool,
    /// Remote supports a server-side move (`MOVE`/`CopyObject`/rename).
    pub supports_move: bool,
    /// Remote supports a server-side copy.
    pub supports_copy: bool,
    /// Remote surfaces strong `ETag` validators usable as conditional anchors.
    pub supports_etag: bool,
}

impl RemoteCapabilities {
    /// Fully-capable reference remote (all conditional + ancillary features).
    pub const FULL: Self = Self {
        conditional_write: true,
        conditional_delete: true,
        supports_move: true,
        supports_copy: true,
        supports_etag: true,
    };
}

/// Read-only local port used by the planner.
pub trait LocalSyncPort {
    /// Loads a path/digest local snapshot.
    ///
    /// # Errors
    ///
    /// Storage / validation errors from the local owner.
    fn snapshot(&self) -> Result<LocalSnapshot, LomoError>;

    /// Reads only the selected partitions where the local owner supports scoped reads.
    ///
    /// # Errors
    /// Local snapshot or storage failures.
    fn snapshot_under(
        &self,
        partitions: Option<&[SyncPartition]>,
    ) -> Result<LocalSnapshot, LomoError> {
        let mut snapshot = self.snapshot()?;
        if let Some(partitions) = partitions {
            snapshot.entries.retain(|entry| {
                SyncPartition::for_path(entry.path.as_str())
                    .is_some_and(|partition| partitions.contains(&partition))
            });
        }
        Ok(snapshot)
    }

    /// # Errors
    /// The local snapshot cannot be read.
    fn workspace_generation(&self) -> Result<Option<String>, LomoError> {
        self.snapshot()
            .map(|snapshot| snapshot.workspace_generation)
    }

    /// Visits only local facts in the selected partition for the indexed planner.
    ///
    /// # Errors
    /// Local snapshot, scratch storage or visitor failure.
    fn visit_partition_facts(
        &self,
        partition: &SyncPartition,
        visit: &mut dyn FnMut(String, String) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        for entry in self
            .snapshot_under(Some(std::slice::from_ref(partition)))?
            .entries
        {
            visit(
                entry.path.as_str().to_owned(),
                entry.digest.as_str().to_owned(),
            )?;
        }
        Ok(())
    }

    /// Streams the local evidence of a flat workspace into a bounded comparison.
    /// # Errors
    /// Local snapshot, scratch storage or visitor failure.
    fn visit_sync_facts(
        &self,
        visit: &mut dyn FnMut(String, String) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        for entry in self.snapshot()?.entries {
            visit(
                entry.path.as_str().to_owned(),
                entry.digest.as_str().to_owned(),
            )?;
        }
        Ok(())
    }

    /// Returns local differences without introducing negative evidence for omitted paths.
    ///
    /// # Errors
    /// Snapshot or baseline read failure.
    fn dirty_partitions(
        &self,
        paths: &SyncPaths,
        state: &mut SyncStateStore,
    ) -> Result<BTreeSet<SyncPartition>, LomoError> {
        crate::machine::dirty_sync_partitions(paths, state, self.snapshot()?)
    }

    /// Publishes an optional local directory witness after a complete, settled audit.
    ///
    /// # Errors
    /// Durable partition storage failure.
    fn record_completed_partition(
        &self,
        _partition: &SyncPartition,
        _state: &mut SyncStateStore,
    ) -> Result<(), LomoError> {
        Ok(())
    }
}

/// Local planner port over file-backed, immutable snapshot facts.
pub struct DiskLocalSnapshotPort {
    generation: String,
    inventory: SyncLocalInventory,
}

impl DiskLocalSnapshotPort {
    #[must_use]
    pub fn new(generation: &WorkspaceGenerationId, inventory: SyncLocalInventory) -> Self {
        Self {
            generation: generation.as_str().to_owned(),
            inventory,
        }
    }
}

impl LocalSyncPort for DiskLocalSnapshotPort {
    fn snapshot(&self) -> Result<LocalSnapshot, LomoError> {
        self.snapshot_under(None)
    }

    fn snapshot_under(
        &self,
        partitions: Option<&[SyncPartition]>,
    ) -> Result<LocalSnapshot, LomoError> {
        let mut entries = Vec::new();
        let mut append = |path: String, digest: String| {
            entries.push(LocalPathEntry {
                path: SyncPath::parse(&path)?,
                digest: ContentDigest::parse(&digest)?,
            });
            Ok(())
        };
        if let Some(partitions) = partitions {
            for partition in partitions {
                self.inventory
                    .visit(Some(partition.prefix()), &mut append)?;
            }
        } else {
            self.inventory.visit(None, append)?;
        }
        Ok(LocalSnapshot {
            entries,
            workspace_generation: Some(self.generation.clone()),
        })
    }

    fn workspace_generation(&self) -> Result<Option<String>, LomoError> {
        Ok(Some(self.generation.clone()))
    }

    fn visit_sync_facts(
        &self,
        visit: &mut dyn FnMut(String, String) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        self.inventory.visit(None, visit)
    }

    fn dirty_partitions(
        &self,
        paths: &SyncPaths,
        state: &mut SyncStateStore,
    ) -> Result<BTreeSet<SyncPartition>, LomoError> {
        let _migrated = crate::durable::ensure_baseline_migrated(paths, state)?;
        let mut dirty = BTreeSet::new();
        self.inventory.visit_changes(state, |path| {
            dirty.extend(SyncPartition::for_path(path));
            Ok(())
        })?;
        Ok(dirty)
    }
}

/// Combines bounded directory observations with a loader for selected subtrees.
pub struct PartitionLocalPort<F> {
    generation: WorkspaceGenerationId,
    directories: BTreeMap<SyncPartition, String>,
    load: F,
}

impl<F> PartitionLocalPort<F>
where
    F: Fn(&[SyncPartition], &SyncLocalInventory) -> Result<(), LomoError>,
{
    #[must_use]
    pub const fn new(
        generation: WorkspaceGenerationId,
        directories: BTreeMap<SyncPartition, String>,
        load: F,
    ) -> Self {
        Self {
            generation,
            directories,
            load,
        }
    }
}

impl<F> LocalSyncPort for PartitionLocalPort<F>
where
    F: Fn(&[SyncPartition], &SyncLocalInventory) -> Result<(), LomoError>,
{
    fn snapshot(&self) -> Result<LocalSnapshot, LomoError> {
        let partitions = self.directories.keys().cloned().collect::<Vec<_>>();
        self.snapshot_under(Some(&partitions))
    }

    fn snapshot_under(
        &self,
        partitions: Option<&[SyncPartition]>,
    ) -> Result<LocalSnapshot, LomoError> {
        let Some(partitions) = partitions else {
            return self.snapshot();
        };
        let inventory = SyncLocalInventory::open()?;
        (self.load)(partitions, &inventory)?;
        DiskLocalSnapshotPort::new(&self.generation, inventory).snapshot_under(Some(partitions))
    }

    fn workspace_generation(&self) -> Result<Option<String>, LomoError> {
        Ok(Some(self.generation.as_str().to_owned()))
    }

    fn visit_partition_facts(
        &self,
        partition: &SyncPartition,
        visit: &mut dyn FnMut(String, String) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let inventory = SyncLocalInventory::open()?;
        (self.load)(std::slice::from_ref(partition), &inventory)?;
        inventory.visit(Some(partition.prefix()), visit)
    }

    fn dirty_partitions(
        &self,
        _paths: &SyncPaths,
        state: &mut SyncStateStore,
    ) -> Result<BTreeSet<SyncPartition>, LomoError> {
        let mut previous = state
            .local_partition_observations()?
            .into_iter()
            .map(|(key, value)| Ok((SyncPartition::parse(&key)?, value)))
            .collect::<Result<BTreeMap<_, _>, LomoError>>()?;
        let mut dirty = BTreeSet::new();
        for (partition, observation) in &self.directories {
            if previous.remove(partition).as_ref() != Some(observation) {
                dirty.insert(partition.clone());
            }
        }
        dirty.extend(previous.into_keys());
        Ok(dirty)
    }

    fn record_completed_partition(
        &self,
        partition: &SyncPartition,
        state: &mut SyncStateStore,
    ) -> Result<(), LomoError> {
        state.update_local_partition_observation(
            partition.prefix(),
            self.directories.get(partition).map(String::as_str),
        )
    }
}

/// Remote transport port: list + execute prepared batch + verify.
pub trait RemoteSyncPort {
    /// Whether this provider owns the path in the current cycle.
    ///
    /// Excluded paths cannot supply evidence for absence or enter the plan.
    fn includes_path(&self, _path: &str) -> bool {
        true
    }

    /// Whether a sharded directory is owned by this provider in the current lane.
    fn includes_partition(&self, _partition: &SyncPartition) -> bool {
        true
    }

    /// Lists remote objects (may be incomplete).
    ///
    /// Default single-shot path remains page-bounded via [`RemoteSnapshot::new`]. Host residual
    /// multi-page listings use [`Self::list_remote_pages`] so the cycle never materializes a
    /// multi-page payload into one `RemoteSnapshot`.
    ///
    /// # Errors
    ///
    /// Network / validation errors from the adapter.
    fn list_remote(&self) -> Result<RemoteSnapshot, LomoError>;

    /// Streams remote listing pages (each page ≤ action page ceiling) without multi-page materialize.
    ///
    /// Default falls back to one page from [`Self::list_remote`] so existing adapters keep compiling.
    /// Host residual fakes and future production adapters override to yield real pages.
    ///
    /// # Errors
    ///
    /// Network / validation / resource-limit errors from the adapter or page construction.
    fn list_remote_pages(&self) -> Result<RemoteListingStream, LomoError> {
        let snap = self.list_remote()?;
        Ok(RemoteListingStream::from_single_snapshot(snap))
    }

    /// Visits bounded listing pages and returns the evidence covering the whole enumeration.
    ///
    /// # Errors
    /// Reports provider and consumer failures. A failed consumer terminates the enumeration.
    fn visit_remote_pages(
        &self,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        self.list_remote_pages()?.visit(visit)
    }

    /// Prefixes that own the current listing. An unrestricted adapter loads all baseline paths.
    fn partition_scope(&self) -> Option<&[SyncPartition]> {
        None
    }

    /// Discovers shard directories without listing the user objects inside them.
    ///
    /// # Errors
    /// Reports failed or unsupported discovery.
    fn discover_remote_partitions(&self) -> Result<Vec<SyncPartition>, LomoError> {
        Err(validation(
            "remote_partition_discovery_unsupported",
            "provider cannot discover partitions",
        ))
    }

    /// Discovers attachment shards while allowing a transport to skip the document root.
    ///
    /// # Errors
    /// Reports failed or unsupported discovery.
    fn discover_remote_media_partitions(&self) -> Result<Vec<SyncPartition>, LomoError> {
        self.discover_remote_partitions()
    }

    /// Lists only the directory or object prefix of a sharded workspace partition.
    ///
    /// # Errors
    /// Returns an error if the provider cannot establish a partition listing.
    fn list_remote_partition_pages(
        &self,
        _partition: &SyncPartition,
    ) -> Result<RemoteListingStream, LomoError> {
        Err(validation(
            "remote_partition_listing_unsupported",
            "this provider does not support partition listings",
        ))
    }

    /// Visits pages for one shard without retaining other partitions.
    ///
    /// # Errors
    /// Reports provider and consumer failures.
    fn visit_remote_partition_pages(
        &self,
        partition: &SyncPartition,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        self.list_remote_partition_pages(partition)?.visit(visit)
    }

    /// Atomicity this adapter will accept at [`Self::publish`].
    ///
    /// Planner output must match this value. Default is per-path CAS (`WebDAV` / S3). Git overrides
    /// to whole-batch ref CAS so a tree/commit publish is not fed `PerPath` batches.
    fn batch_atomicity(&self) -> BatchAtomicity {
        BatchAtomicity::PerPath
    }

    /// Capability facts this remote honours for conditional mutations.
    ///
    /// The cycle consults these before any remote mutation (`publish_and_verify`): a batch that
    /// requires `conditional_write`/`conditional_delete` the remote lacks fails closed with
    /// `remote_capability_unsupported`. `Err` fails the cycle closed (auth / redirect /
    /// transport). Probed adapters memoize per instance so each cycle probes once.
    ///
    /// # Errors
    ///
    /// Probe / transport errors; adapters with protocol-static capabilities return `Ok`.
    fn remote_capabilities(&self) -> Result<RemoteCapabilities, LomoError>;

    /// Executes a prepared batch (conditional writes only).
    ///
    /// # Errors
    ///
    /// Network / precondition / validation errors.
    fn publish(&self, batch: &PreparedRemoteBatch) -> Result<PublishReceipt, LomoError>;

    /// Re-reads remote state for applied paths (verify before baseline).
    ///
    /// Verification is token-first: an `expected_token` that still matches the observed validator
    /// verifies without re-reading the body; unknown/weak/changed tokens fall back to a streaming
    /// digest check.
    ///
    /// # Errors
    ///
    /// Network / validation errors.
    fn verify(&self, expectations: &[VerifyExpectation]) -> Result<VerifiedRemoteState, LomoError>;

    /// Resolves the content digest (and body) of one remote object on demand.
    ///
    /// Metadata-only listings leave [`RemotePathEntry::digest`] unresolved; the planner resolves
    /// only the paths it needs for byte-level decisions. `Ok(None)` means the object vanished
    /// since listing. The digest is SHA-256 over the returned bytes — never a metadata guess.
    ///
    /// # Errors
    ///
    /// Network / validation / storage errors.
    fn resolve_remote_object(
        &self,
        path: &SyncPath,
    ) -> Result<Option<RemoteResolvedObject>, LomoError> {
        let _: &SyncPath = path;
        Err(validation(
            "remote_object_resolution_unsupported",
            "remote port does not implement on-demand digest resolution",
        ))
    }

    /// Loads one remote object for conflict materialize (conflict paths only, never a listing GET).
    ///
    /// `Ok(None)` means the object is absent. Digest mismatch and transport failures are errors
    /// (fail closed; never invent bytes).
    ///
    /// # Errors
    ///
    /// Network / validation / storage when the object exists but cannot be loaded or does not
    /// match `expected_digest`.
    fn load_object(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Option<Vec<u8>>, LomoError>;
}

/// One remote listing stream: overall completeness + ordered page buffers (≤512 each).
///
/// Pages are consumed by the streaming planner; only path keys are retained across pages.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RemoteListingStream {
    /// Overall completeness of the multi-page listing (Complete only when the full set is known).
    pub overall_completeness: SnapshotCompleteness,
    /// Page buffers already page-bounded (never a multi-page materialize of all entries).
    pub pages: Vec<Vec<RemotePathEntry>>,
    /// Snapshot-level CAS token for whole-batch providers (Git branch tip). Per-path: `None`.
    pub snapshot_revision: Option<String>,
}

pub type RemotePageVisitor<'a> = dyn FnMut(Vec<RemotePathEntry>) -> Result<(), LomoError> + 'a;

/// Completeness and CAS authority of an entire streamed listing.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RemoteListingEvidence {
    pub completeness: SnapshotCompleteness,
    pub snapshot_revision: Option<String>,
}

impl RemoteListingEvidence {
    #[must_use]
    pub const fn per_path(incomplete: bool) -> Self {
        Self {
            completeness: if incomplete {
                SnapshotCompleteness::Incomplete
            } else {
                SnapshotCompleteness::Complete
            },
            snapshot_revision: None,
        }
    }
}

impl RemoteListingStream {
    pub(crate) fn collect(
        run: impl FnOnce(&mut RemotePageVisitor<'_>) -> Result<RemoteListingEvidence, LomoError>,
    ) -> Result<Self, LomoError> {
        let mut pages = Vec::new();
        let evidence = run(&mut |page| {
            pages.push(page);
            Ok(())
        })?;
        Self::from_pages_with_revision(evidence.completeness, pages, evidence.snapshot_revision)
    }

    fn visit(self, visit: &mut RemotePageVisitor<'_>) -> Result<RemoteListingEvidence, LomoError> {
        for page in self.pages {
            visit(page)?;
        }
        Ok(RemoteListingEvidence {
            completeness: self.overall_completeness,
            snapshot_revision: self.snapshot_revision,
        })
    }
    /// Builds a stream from a single already page-bounded snapshot (default adapter fallback).
    #[must_use]
    pub fn from_single_snapshot(snapshot: RemoteSnapshot) -> Self {
        let overall_completeness = snapshot.completeness;
        let pages = if snapshot.entries.is_empty() {
            Vec::new()
        } else {
            vec![snapshot.entries]
        };
        Self {
            overall_completeness,
            pages,
            snapshot_revision: snapshot.snapshot_revision,
        }
    }

    /// Builds a multi-page stream after validating each page size.
    ///
    /// # Errors
    ///
    /// Resource-limit when any page exceeds the action page ceiling.
    pub fn from_pages(
        overall_completeness: SnapshotCompleteness,
        pages: Vec<Vec<RemotePathEntry>>,
    ) -> Result<Self, LomoError> {
        Self::from_pages_with_revision(overall_completeness, pages, None)
    }

    /// Builds a multi-page stream with an explicit snapshot CAS token (Git branch tip).
    ///
    /// # Errors
    ///
    /// Resource-limit when any page exceeds the action page ceiling.
    pub fn from_pages_with_revision(
        overall_completeness: SnapshotCompleteness,
        pages: Vec<Vec<RemotePathEntry>>,
        snapshot_revision: Option<String>,
    ) -> Result<Self, LomoError> {
        for page in &pages {
            if page.len() > MAX_ACTION_PAGE_ITEMS {
                return Err(crate::error::resource_limit(
                    "remote_snapshot_page_too_large",
                    "streaming remote page exceeds the 512-item action page limit",
                ));
            }
        }
        Ok(Self {
            overall_completeness,
            pages,
            snapshot_revision,
        })
    }

    /// Yields page results for [`crate::machine::plan_intents_streaming`].
    pub fn into_page_iter(self) -> impl Iterator<Item = Result<Vec<RemotePathEntry>, LomoError>> {
        self.pages.into_iter().map(Ok)
    }
}

/// A remote object resolved on demand: proven content digest plus its body bytes.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RemoteResolvedObject {
    /// SHA-256 over `body` — computed, never taken from provider metadata.
    pub digest: ContentDigest,
    /// Full object body (already page/object-bounded upstream; re-used for conflict/pull bodies).
    pub body: Vec<u8>,
}

/// In-memory fake local port for hermetic contracts.
#[derive(Clone, Debug, Default)]
pub struct FakeLocalPort {
    pub entries: Vec<LocalPathEntry>,
}

impl LocalSyncPort for FakeLocalPort {
    fn snapshot(&self) -> Result<LocalSnapshot, LomoError> {
        Ok(LocalSnapshot {
            entries: self.entries.clone(),
            workspace_generation: None,
        })
    }
}

/// Read-only bridge from `lomo-store` coarse snapshot facts into the provider-neutral planner.
///
/// The bridge deliberately owns copied path/digest facts only. It cannot open `SQLite`, read memo
/// bodies, or mutate the workspace, so `lomo-store` remains the sole local authority.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct StoreLocalSnapshotPort {
    snapshot: LocalSnapshot,
}

impl StoreLocalSnapshotPort {
    /// Builds a local port from one generation-fenced store snapshot.
    ///
    /// # Errors
    ///
    /// Validation when the generation is empty or any path/digest is invalid.
    pub fn from_store_snapshot<I, P, D>(
        workspace_generation: &str,
        entries: I,
    ) -> Result<Self, LomoError>
    where
        I: IntoIterator<Item = (P, D)>,
        P: Into<String>,
        D: Into<String>,
    {
        if workspace_generation.is_empty() {
            return Err(validation(
                "local_snapshot_generation_empty",
                "store local snapshot requires a workspace generation fence",
            ));
        }
        let entries = entries
            .into_iter()
            .map(|(path, digest)| {
                Ok(LocalPathEntry {
                    path: SyncPath::parse(&path.into())?,
                    digest: ContentDigest::parse(&digest.into())?,
                })
            })
            .collect::<Result<Vec<_>, LomoError>>()?;
        Ok(Self {
            snapshot: LocalSnapshot {
                entries,
                workspace_generation: Some(workspace_generation.to_owned()),
            },
        })
    }

    /// Returns the copied planner snapshot without requiring callers to import the port trait.
    ///
    /// # Errors
    ///
    /// This in-memory bridge cannot fail after construction; the result type keeps the same
    /// boundary as [`LocalSyncPort::snapshot`].
    pub fn snapshot(&self) -> Result<LocalSnapshot, LomoError> {
        Ok(self.snapshot.clone())
    }
}

impl LocalSyncPort for StoreLocalSnapshotPort {
    fn snapshot(&self) -> Result<LocalSnapshot, LomoError> {
        Ok(self.snapshot.clone())
    }
}

/// In-memory object source for hermetic `EnsurePresent` body binding (path → candidate bytes).
///
/// Mirrors adapter `*ObjectSource` contracts: load fails closed when the path is unknown or when
/// SHA-256(bytes) ≠ the intent digest.
#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub struct MapRemoteObjectSource {
    pub objects: BTreeMap<String, Vec<u8>>,
}

impl MapRemoteObjectSource {
    /// Builds an empty map source.
    #[must_use]
    pub const fn empty() -> Self {
        Self {
            objects: BTreeMap::new(),
        }
    }

    /// Builds a map source from `(path, bytes)` pairs.
    #[must_use]
    pub fn from_entries<I, P>(entries: I) -> Self
    where
        I: IntoIterator<Item = (P, Vec<u8>)>,
        P: Into<String>,
    {
        let mut objects = BTreeMap::new();
        for (path, bytes) in entries {
            objects.insert(path.into(), bytes);
        }
        Self { objects }
    }

    /// Inserts or replaces bytes for a path.
    pub fn insert(&mut self, path: impl Into<String>, bytes: Vec<u8>) {
        self.objects.insert(path.into(), bytes);
    }

    /// Loads body bytes only when SHA-256 matches the intent digest (fail-closed).
    ///
    /// # Errors
    ///
    /// Validation when the path is missing or the digest does not match the body.
    pub fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError> {
        let bytes = self.objects.get(path.as_str()).ok_or_else(|| {
            validation(
                "fake_remote_object_source_missing",
                "fake remote object source has no bytes for the ensure-present path",
            )
        })?;
        let digest = lomo_core::hex_encode(&Sha256::digest(bytes));
        if digest != expected_digest.as_str() {
            return Err(validation(
                "fake_remote_object_source_digest_mismatch",
                "fake remote object source digest does not match the ensure-present intent",
            ));
        }
        Ok(bytes.clone())
    }
}

/// One successful `EnsurePresent` publish observed by the fake remote (body-digest coupled).
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct FakePublishedBody {
    pub path: String,
    pub digest: String,
    pub body: Vec<u8>,
}

/// In-memory fake remote port for hermetic contracts.
///
/// When `objects` is non-empty **or** `require_body_for_ensure_present` is true, every
/// `EnsurePresent` intent must load body bytes whose SHA-256 equals the intent digest before the
/// canned receipt is returned. Empty batches and non-present intents never require a body.
///
/// Host residual streaming: when `listing_pages` is set, [`RemoteSyncPort::list_remote_pages`]
/// yields those pages (each ≤512) without multi-page materialize into one snapshot.
#[derive(Debug)]
pub struct FakeRemotePort {
    pub snapshot: RemoteSnapshot,
    pub publish_receipt: PublishReceipt,
    pub verify_state: VerifiedRemoteState,
    pub objects: MapRemoteObjectSource,
    /// When true, `EnsurePresent` fails closed unless a digest-matched body is available even if
    /// the object map is empty (explicit body-wire mode for conflict apply contracts).
    pub require_body_for_ensure_present: bool,
    /// Optional multi-page listing for host residual streaming cycle (pages already ≤512 each).
    pub listing_pages: Option<RemoteListingStream>,
    /// Capability facts reported by `remote_capabilities` (default: fully-capable reference).
    pub capabilities: RemoteCapabilities,
    pub publish_calls: Mutex<u32>,
    pub verify_calls: Mutex<u32>,
    pub list_pages_calls: Mutex<u32>,
    pub published_bodies: Mutex<Vec<FakePublishedBody>>,
}

impl FakeRemotePort {
    /// Builds a fake remote with fixed snapshot / receipt / verify fixtures (no body binding).
    ///
    /// Prefer [`Self::with_objects`] when exercising `EnsurePresent` publish paths that must bind
    /// real candidate bodies (conflict KeepLocal/Merged apply).
    #[must_use]
    pub const fn new(
        snapshot: RemoteSnapshot,
        publish_receipt: PublishReceipt,
        verify_state: VerifiedRemoteState,
    ) -> Self {
        Self {
            snapshot,
            publish_receipt,
            verify_state,
            objects: MapRemoteObjectSource::empty(),
            require_body_for_ensure_present: false,
            listing_pages: None,
            capabilities: RemoteCapabilities::FULL,
            publish_calls: Mutex::new(0),
            verify_calls: Mutex::new(0),
            list_pages_calls: Mutex::new(0),
            published_bodies: Mutex::new(Vec::new()),
        }
    }

    /// Builds a fake remote that validates `EnsurePresent` body digests against `objects`.
    #[must_use]
    pub fn with_objects(
        snapshot: RemoteSnapshot,
        publish_receipt: PublishReceipt,
        verify_state: VerifiedRemoteState,
        objects: MapRemoteObjectSource,
    ) -> Self {
        let mut port = Self::new(snapshot, publish_receipt, verify_state);
        port.objects = objects;
        port.require_body_for_ensure_present = true;
        port
    }

    /// Attaches a multi-page listing stream (host residual streaming cycle).
    ///
    /// [`RemoteSyncPort::list_remote`] still returns the single-shot `snapshot` field (page-bounded).
    /// Streaming residual cycle uses [`RemoteSyncPort::list_remote_pages`].
    #[must_use]
    pub fn with_listing_pages(mut self, stream: RemoteListingStream) -> Self {
        self.listing_pages = Some(stream);
        self
    }

    /// Pins capability facts (default [`RemoteCapabilities::FULL`]; use `Default` for a
    /// remote that honours no conditional operation).
    #[must_use]
    pub const fn with_capabilities(mut self, capabilities: RemoteCapabilities) -> Self {
        self.capabilities = capabilities;
        self
    }

    /// Forces body validation for every `EnsurePresent` even when the object map is empty.
    #[must_use]
    pub const fn requiring_body(mut self) -> Self {
        self.require_body_for_ensure_present = true;
        self
    }

    #[must_use]
    pub fn publish_call_count(&self) -> u32 {
        self.publish_calls.lock().map_or(0, |guard| *guard)
    }

    #[must_use]
    pub fn verify_call_count(&self) -> u32 {
        self.verify_calls.lock().map_or(0, |guard| *guard)
    }

    #[must_use]
    pub fn list_pages_call_count(&self) -> u32 {
        self.list_pages_calls.lock().map_or(0, |guard| *guard)
    }

    /// Returns bodies accepted by the last successful `EnsurePresent` publishes (digest-coupled).
    #[must_use]
    pub fn published_bodies(&self) -> Vec<FakePublishedBody> {
        self.published_bodies
            .lock()
            .map_or_else(|_| Vec::new(), |guard| guard.clone())
    }
}

impl RemoteSyncPort for FakeRemotePort {
    fn load_object(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Option<Vec<u8>>, LomoError> {
        let Some(bytes) = self.objects.objects.get(path.as_str()) else {
            return Ok(None);
        };
        let digest = lomo_core::hex_encode(&Sha256::digest(bytes));
        if digest != expected_digest.as_str() {
            return Err(validation(
                "fake_remote_object_source_digest_mismatch",
                "fake remote object source digest does not match the conflict candidate digest",
            ));
        }
        Ok(Some(bytes.clone()))
    }

    fn list_remote(&self) -> Result<RemoteSnapshot, LomoError> {
        Ok(self.snapshot.clone())
    }

    fn list_remote_pages(&self) -> Result<RemoteListingStream, LomoError> {
        if let Ok(mut guard) = self.list_pages_calls.lock() {
            *guard = guard.saturating_add(1);
        }
        if let Some(pages) = self.listing_pages.as_ref() {
            return Ok(pages.clone());
        }
        Ok(RemoteListingStream::from_single_snapshot(
            self.snapshot.clone(),
        ))
    }

    fn remote_capabilities(&self) -> Result<RemoteCapabilities, LomoError> {
        Ok(self.capabilities)
    }

    fn publish(&self, batch: &PreparedRemoteBatch) -> Result<PublishReceipt, LomoError> {
        let must_bind_body =
            self.require_body_for_ensure_present || !self.objects.objects.is_empty();
        if must_bind_body {
            let mut accepted = Vec::new();
            for intent in &batch.intents {
                if let ProviderNeutralIntent::EnsurePresent { path, digest, .. } = intent {
                    // behavior-contract: loop-io-ok: FakeObjectSource is an in-memory map probe,
                    // not boundary I/O; one lookup per distinct EnsurePresent is inherent.
                    let body = self.objects.load_bytes(path, digest)?;
                    accepted.push(FakePublishedBody {
                        path: path.as_str().to_owned(),
                        digest: digest.as_str().to_owned(),
                        body,
                    });
                }
            }
            if let Ok(mut guard) = self.published_bodies.lock() {
                *guard = accepted;
            }
        }
        if let Ok(mut guard) = self.publish_calls.lock() {
            *guard = guard.saturating_add(1);
        }
        // Page-scoped honesty: return only receipt rows whose path is in this batch.
        // Full canned multi-page fixtures remain valid; each publish sees its page slice only.
        let batch_paths: BTreeMap<&str, ()> = batch
            .intents
            .iter()
            .map(|intent| match intent {
                ProviderNeutralIntent::EnsurePresent { path, .. }
                | ProviderNeutralIntent::EnsureAbsent { path, .. }
                | ProviderNeutralIntent::PullPresent { path, .. }
                | ProviderNeutralIntent::OpenConflict { path, .. }
                | ProviderNeutralIntent::ReportUnrecognized { path }
                | ProviderNeutralIntent::Hold { path, .. } => (path.as_str(), ()),
            })
            .collect();
        let path_results = self
            .publish_receipt
            .path_results
            .iter()
            .filter(|(path, _status)| batch_paths.contains_key(path.as_str()))
            .cloned()
            .collect();
        Ok(PublishReceipt { path_results })
    }

    fn resolve_remote_object(
        &self,
        path: &SyncPath,
    ) -> Result<Option<RemoteResolvedObject>, LomoError> {
        let Some(bytes) = self.objects.objects.get(path.as_str()) else {
            return Ok(None);
        };
        Ok(Some(RemoteResolvedObject {
            digest: ContentDigest::from_bytes(bytes),
            body: bytes.clone(),
        }))
    }

    fn verify(&self, expectations: &[VerifyExpectation]) -> Result<VerifiedRemoteState, LomoError> {
        if let Ok(mut guard) = self.verify_calls.lock() {
            *guard = guard.saturating_add(1);
        }
        // Page-scoped honesty: filter canned verify fixtures to the requested paths only.
        // Empty request → empty results (domain-empty; not a silent full-fixture dump).
        if expectations.is_empty() {
            return Ok(VerifiedRemoteState {
                results: Vec::new(),
            });
        }
        let wanted: BTreeMap<&str, ()> = expectations
            .iter()
            .map(|expectation| (expectation.path.as_str(), ()))
            .collect();
        let results = self
            .verify_state
            .results
            .iter()
            .filter(|status| wanted.contains_key(verify_status_path(status)))
            .cloned()
            .collect();
        Ok(VerifiedRemoteState { results })
    }
}

fn verify_status_path(status: &crate::pipeline::VerifyStatus) -> &str {
    match status {
        crate::pipeline::VerifyStatus::Verified { path, .. }
        | crate::pipeline::VerifyStatus::AbsentVerified { path }
        | crate::pipeline::VerifyStatus::Failed { path, .. } => path.as_str(),
    }
}
