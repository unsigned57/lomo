use lomo_core::LomoError;
use lomo_sync::{
    ContentDigest, MapRemoteObjectSource, PreparedRemoteBatch, ProviderNeutralIntent,
    PublishObjectSource, PublishReceipt, RemoteCapabilities, RemoteListingStream,
    RemoteResolvedObject, RemoteSnapshot, RemoteSyncPort, SyncPath, VerifiedRemoteState,
    VerifyExpectation, VerifyStatus, sync_validation as validation,
};
use std::{collections::BTreeMap, sync::Mutex};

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
        *self
            .publish_calls
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    #[must_use]
    pub fn verify_call_count(&self) -> u32 {
        *self
            .verify_calls
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    #[must_use]
    pub fn list_pages_call_count(&self) -> u32 {
        *self
            .list_pages_calls
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    /// Returns bodies accepted by the last successful `EnsurePresent` publishes (digest-coupled).
    #[must_use]
    pub fn published_bodies(&self) -> Vec<FakePublishedBody> {
        self.published_bodies
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone()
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
        let digest = ContentDigest::from_bytes(bytes);
        if &digest != expected_digest {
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
        *self
            .list_pages_calls
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) += 1;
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
        *self
            .publish_calls
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) += 1;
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
        *self
            .verify_calls
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) += 1;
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

fn verify_status_path(status: &VerifyStatus) -> &str {
    match status {
        VerifyStatus::Verified { path, .. }
        | VerifyStatus::AbsentVerified { path }
        | VerifyStatus::Failed { path, .. } => path.as_str(),
    }
}

/// Run a read-only plan with genuinely empty local and remote snapshots.
///
/// # Errors
/// Returns the snapshot or durable session error from the planner.
pub fn inspect_sync_cycle_plan(
    paths: &lomo_sync::SyncPaths,
) -> Result<lomo_sync::SyncCyclePlanSummary, LomoError> {
    let local = lomo_sync::LocalSnapshot {
        entries: Vec::new(),
        workspace_generation: None,
    };
    let remote = FakeRemotePort::new(
        RemoteSnapshot::new(lomo_sync::SnapshotCompleteness::Complete, Vec::new())?,
        PublishReceipt {
            path_results: Vec::new(),
        },
        VerifiedRemoteState {
            results: Vec::new(),
        },
    );
    lomo_sync::inspect_sync_cycle_plan_with_ports(paths, &local, &remote, false, None)
}
