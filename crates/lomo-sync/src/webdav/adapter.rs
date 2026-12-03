//! `RemoteSyncPort` implementation for `WebDAV` (protocol adapter only).

use std::collections::{BTreeMap, BTreeSet};
use std::io::BufReader;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Duration;

use sha2::{Digest, Sha256};
use url::Url;

use crate::error::{resource_limit, storage, validation};
use crate::limits::{
    MAX_ACTION_PAGE_ITEMS, MAX_WEBDAV_OBJECT_BYTES, MAX_WEBDAV_SNAPSHOT_ENTRIES,
    MAX_WEBDAV_TRAVERSAL_DEPTH,
};
use crate::pipeline::{
    BatchAtomicity, ContentDigest, PathPublishStatus, PreparedRemoteBatch, ProviderNeutralIntent,
    PublishReceipt, RemoteDigestFact, RemotePathEntry, RemoteSnapshot, RemoteValidator, SyncPath,
    VerifiedRemoteState, VerifyExpectation, VerifyStatus,
};
use crate::ports::{
    RemoteCapabilities, RemoteListingEvidence, RemoteListingStream, RemotePageVisitor,
    RemoteResolvedObject, RemoteSyncPort,
};
use crate::webdav::endpoint::{WebDavCredentials, WebDavEndpoint};
use crate::webdav::multistatus::{MultistatusResource, visit_multistatus};
use crate::webdav::transport::WebDavTransport;
use lomo_core::LomoError;

/// Supplies object bytes for `EnsurePresent` publishes (path → digest map known to the planner).
///
/// Production will resolve digests via store/workspace; hermetic tests supply a map.
pub trait WebDavObjectSource {
    /// Loads full object bytes for a workspace-relative path that the planner intends to publish.
    ///
    /// # Errors
    ///
    /// Validation when the path is unknown or bytes are unavailable.
    fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError>;
}

/// In-memory object source for hermetic contracts.
#[derive(Clone, Debug, Default)]
pub struct MapObjectSource {
    pub objects: BTreeMap<String, Vec<u8>>,
}

impl WebDavObjectSource for MapObjectSource {
    fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError> {
        let bytes = self.objects.get(path.as_str()).ok_or_else(|| {
            validation(
                "webdav_object_source_missing",
                "webdav object source has no bytes for the ensure-present path",
            )
        })?;
        let digest = lomo_core::hex_encode(&Sha256::digest(bytes));
        if digest != expected_digest.as_str() {
            return Err(validation(
                "webdav_object_source_digest_mismatch",
                "webdav object source digest does not match the ensure-present intent",
            ));
        }
        Ok(bytes.clone())
    }
}

/// `WebDAV` remote adapter implementing the public [`RemoteSyncPort`].
pub struct WebDavAdapter<S: WebDavObjectSource> {
    transport: WebDavTransport,
    objects: S,
    /// When set, force snapshot completeness to Incomplete after listing (test injection).
    force_incomplete: bool,
    /// Memoized capability probe for this adapter instance (one probe per cycle).
    capabilities: Mutex<Option<RemoteCapabilities>>,
}

impl<S: WebDavObjectSource> WebDavAdapter<S> {
    /// Constructs an adapter for dark-host tests and future composition (not production DI).
    ///
    /// # Errors
    ///
    /// Transport construction errors (temp dir / client).
    pub fn connect(
        endpoint: WebDavEndpoint,
        credentials: WebDavCredentials,
        temp_dir: impl Into<PathBuf>,
        objects: S,
        timeout: Duration,
    ) -> Result<Self, LomoError> {
        let transport = WebDavTransport::new(endpoint, credentials, temp_dir, timeout)?;
        Ok(Self {
            transport,
            objects,
            force_incomplete: false,
            capabilities: Mutex::new(None),
        })
    }

    /// Test-only: mark the next snapshot incomplete regardless of traversal outcome.
    #[must_use]
    pub const fn with_force_incomplete(mut self, force: bool) -> Self {
        self.force_incomplete = force;
        self
    }

    /// Read-only capability probe (`OPTIONS` + `PROPFIND` Depth=0).
    ///
    /// # Errors
    ///
    /// Wire / auth errors from the transport.
    pub fn preflight(&self) -> Result<RemoteCapabilities, LomoError> {
        self.transport.probe_capabilities()
    }

    /// Single-shot list capped at [`MAX_WEBDAV_SNAPSHOT_ENTRIES`] (≤512). Extra remote keys mark Incomplete.
    /// Visits page-bounded remote rows as the protocol produces them.
    fn visit_pages_under(
        &self,
        root: &Url,
        max_entries: usize,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        let mut current_page: Vec<RemotePathEntry> = Vec::new();
        let mut total_entries = 0usize;
        let mut incomplete = self.force_incomplete;
        self.collect_into_pages(
            root,
            0,
            max_entries,
            visit,
            &mut current_page,
            &mut total_entries,
            &mut incomplete,
        )?;
        if !current_page.is_empty() {
            visit(current_page)?;
        }
        Ok(RemoteListingEvidence::per_path(incomplete))
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "page collector is a private recursive walk with shared page state"
    )]
    fn collect_into_pages(
        &self,
        collection_url: &Url,
        depth: usize,
        max_entries: usize,
        visit: &mut RemotePageVisitor<'_>,
        current_page: &mut Vec<RemotePathEntry>,
        total_entries: &mut usize,
        incomplete: &mut bool,
    ) -> Result<(), LomoError> {
        if depth > MAX_WEBDAV_TRAVERSAL_DEPTH {
            *incomplete = true;
            return Ok(());
        }
        if *total_entries >= max_entries {
            *incomplete = true;
            return Ok(());
        }
        let body = match self.transport.propfind(collection_url, 1) {
            Ok(bytes) => bytes,
            Err(error)
                if depth == 0
                    && collection_url != self.transport.endpoint().url()
                    && error.code() == "webdav_not_found" =>
            {
                return Ok(());
            }
            Err(_error) => {
                // Any subtree failure → incomplete snapshot (no delete derivation).
                *incomplete = true;
                return Ok(());
            }
        };
        let mut child_dirs = BTreeSet::new();
        let endpoint = self.transport.endpoint();
        let mut consumer_failure = None;
        let listed = visit_multistatus(endpoint, BufReader::new(body), |resource| {
            let href = if resource.is_directory {
                format!("{}/", resource.relative_path)
            } else {
                resource.relative_path.clone()
            };
            let child_url = endpoint.resolve_path(&href)?;
            if resource.is_directory && child_url == *collection_url {
                return Ok(());
            }
            {
                let is_child = child_url
                    .path()
                    .strip_prefix(collection_url.path())
                    .is_some_and(|name| {
                        !name.trim_end_matches('/').is_empty()
                            && !name.trim_end_matches('/').contains('/')
                    });
                if !is_child {
                    return Err(validation(
                        "webdav_listing_outside_collection",
                        "Depth=1 listing returned a path outside its immediate children",
                    ));
                }
            }
            if resource.is_directory {
                child_dirs.insert(child_url);
            } else if *total_entries < max_entries {
                current_page.push(Self::snapshot_file(&resource)?);
                *total_entries = total_entries.saturating_add(1);
                if current_page.len() == MAX_ACTION_PAGE_ITEMS
                    && let Err(error) = visit(std::mem::take(current_page))
                {
                    consumer_failure = Some(error.clone());
                    return Err(error);
                }
            } else {
                *incomplete = true;
                return Err(resource_limit(
                    "webdav_snapshot_too_large",
                    "webdav snapshot exceeds the action page entry ceiling",
                ));
            }
            Ok(())
        });
        if let Some(error) = consumer_failure {
            return Err(error);
        }
        if listed.is_err() {
            *incomplete = true;
            return Ok(());
        }

        for child_url in child_dirs {
            if *total_entries >= max_entries {
                *incomplete = true;
                break;
            }
            self.collect_into_pages(
                &child_url,
                depth + 1,
                max_entries,
                visit,
                current_page,
                total_entries,
                incomplete,
            )?;
        }
        Ok(())
    }

    /// Metadata-only listing entry: `PROPFIND` supplies the conditional-update validator
    /// (`ETag`), never the content digest. Body bytes stay untouched at listing time; the digest
    /// is resolved on demand through [`RemoteSyncPort::resolve_remote_object`].
    fn snapshot_file(resource: &MultistatusResource) -> Result<RemotePathEntry, LomoError> {
        let path = SyncPath::parse(&resource.relative_path)?;
        Ok(RemotePathEntry {
            path,
            digest: RemoteDigestFact::Unresolved,
            validator: etag_validator(resource.etag.as_deref()),
        })
    }

    fn publish_ensure_present(
        &self,
        path: &SyncPath,
        digest: &ContentDigest,
        expected_remote_token: Option<&str>,
        observed_parents: &mut BTreeSet<String>,
    ) -> PathPublishStatus {
        // A present-but-empty CAS anchor is malformed input, never "no expectation":
        // the named precondition is unverifiable, so the publish fails closed before
        // any remote mutation (including parent MKCOL).
        if expected_remote_token.is_some_and(crate::pipeline::remote_cas_token_is_malformed) {
            return PathPublishStatus::PreconditionFailed;
        }
        if let Err(error) = self.ensure_parent_collections(path.as_str(), observed_parents) {
            return PathPublishStatus::Failed {
                code: error.code().to_owned(),
            };
        }
        let url = match self.transport.endpoint().resolve_path(path.as_str()) {
            Ok(url) => url,
            Err(error) => {
                return PathPublishStatus::Failed {
                    code: error.code().to_owned(),
                };
            }
        };
        let bytes = match self.objects.load_bytes(path, digest) {
            Ok(bytes) => bytes,
            Err(error) => {
                return PathPublishStatus::Failed {
                    code: error.code().to_owned(),
                };
            }
        };
        let result = match expected_remote_token {
            Some(token) => self.transport.put_bytes(&url, bytes, Some(token), false),
            None => self.transport.put_bytes(&url, bytes, None, true),
        };
        match result {
            Ok(etag) => {
                // The publish receipt token is the server-issued validator only; a missing `ETag`
                // means verify must re-read the body instead of trusting a forged token.
                PathPublishStatus::Applied {
                    new_token: etag.unwrap_or_else(String::new),
                }
            }
            Err(error) if error.code() == "webdav_precondition_failed" => {
                PathPublishStatus::PreconditionFailed
            }
            Err(error) => PathPublishStatus::Failed {
                code: error.code().to_owned(),
            },
        }
    }

    /// Ensures intermediate collection parents exist (`MKCOL` walk) for nested object keys.
    ///
    /// Host flat-key servers hide this; real Nutstore/Nextcloud require parent collections.
    fn ensure_parent_collections(
        &self,
        relative: &str,
        observed_parents: &mut BTreeSet<String>,
    ) -> Result<(), LomoError> {
        let trimmed = relative.trim_matches('/');
        let Some((parent, _)) = trimmed.rsplit_once('/') else {
            return Ok(());
        };
        let mut built = String::new();
        for segment in parent.split('/') {
            if segment.is_empty() {
                return Err(validation(
                    "webdav_parent_segment_empty",
                    "webdav parent collection path must not contain empty segments",
                ));
            }
            if !built.is_empty() {
                built.push('/');
            }
            built.push_str(segment);
            if observed_parents.contains(&built) {
                continue;
            }
            let collection_rel = format!("{built}/");
            let url = self.transport.endpoint().resolve_path(&collection_rel)?;
            self.transport.mkcol(&url)?;
            observed_parents.insert(built.clone());
        }
        Ok(())
    }

    fn publish_ensure_absent(
        &self,
        path: &SyncPath,
        expected_remote_token: &str,
    ) -> PathPublishStatus {
        // An empty CAS anchor on a delete is malformed input: the precondition is
        // unverifiable, so the delete must not proceed unconditionally.
        if crate::pipeline::remote_cas_token_is_malformed(expected_remote_token) {
            return PathPublishStatus::PreconditionFailed;
        }
        let url = match self.transport.endpoint().resolve_path(path.as_str()) {
            Ok(url) => url,
            Err(error) => {
                return PathPublishStatus::Failed {
                    code: error.code().to_owned(),
                };
            }
        };
        match self.transport.delete(&url, Some(expected_remote_token)) {
            Ok(()) => PathPublishStatus::Applied {
                new_token: String::new(),
            },
            Err(error) if error.code() == "webdav_precondition_failed" => {
                PathPublishStatus::PreconditionFailed
            }
            Err(error) if error.code() == "webdav_not_found" => PathPublishStatus::Applied {
                new_token: String::new(),
            },
            Err(error) => PathPublishStatus::Failed {
                code: error.code().to_owned(),
            },
        }
    }

    /// Observes the current validator for one path without downloading the body.
    fn observe_validator(&self, path: &SyncPath) -> Result<ObservedRemote, LomoError> {
        let url = self.transport.endpoint().resolve_path(path.as_str())?;
        match self.transport.propfind(&url, 0) {
            Ok(body) => {
                let mut observed = ObservedRemote::Missing;
                visit_multistatus(
                    self.transport.endpoint(),
                    BufReader::new(body),
                    |resource| {
                        if resource.relative_path == path.as_str() {
                            observed = ObservedRemote::Present {
                                etag: resource.etag,
                            };
                        }
                        Ok(())
                    },
                )?;
                Ok(observed)
            }
            Err(error) if error.code() == "webdav_not_found" => Ok(ObservedRemote::Missing),
            Err(error) => Err(error),
        }
    }

    /// Streams one remote object into a temp file and returns body + computed digest + `ETag`.
    fn fetch_object(&self, path: &SyncPath) -> Result<Option<FetchedObject>, LomoError> {
        let url = self.transport.endpoint().resolve_path(path.as_str())?;
        match self.transport.get_to_temp(&url) {
            Ok((temp_path, etag, digest_hex)) => {
                let bytes = lomo_core::read_bounded(&temp_path, MAX_WEBDAV_OBJECT_BYTES as u64)
                    .map_err(|error| {
                        let _removed: Result<(), std::io::Error> = std::fs::remove_file(&temp_path);
                        match error {
                            lomo_core::BoundedReadError::ExceedsLimit { .. } => resource_limit(
                                "webdav_object_too_large",
                                "webdav object body exceeds the 32 MiB object bound",
                            ),
                            lomo_core::BoundedReadError::Io(error) => storage(
                                "webdav_object_read_failed",
                                &format!("failed to read webdav object body: {error}"),
                            ),
                        }
                    })?;
                let _removed: Result<(), std::io::Error> = std::fs::remove_file(&temp_path);
                Ok(Some((bytes, ContentDigest::parse(&digest_hex)?, etag)))
            }
            Err(error) if error.code() == "webdav_not_found" => Ok(None),
            Err(error) => Err(error),
        }
    }

    /// Token-first verify: when `expected_token` still matches the observed strong `ETag`, the
    /// publish receipt + validator equality are the postcondition — no body re-read. Otherwise
    /// the object is streamed once and its digest compared to the expectation.
    fn verify_expectation(&self, expectation: &VerifyExpectation) -> VerifyStatus {
        let path = &expectation.path;
        let observed = match self.observe_validator(path) {
            Ok(observed) => observed,
            Err(error) => {
                return VerifyStatus::Failed {
                    path: path.clone(),
                    code: error.code().to_owned(),
                };
            }
        };
        let ObservedRemote::Present {
            etag: observed_etag,
        } = observed
        else {
            return match expectation.expected_digest {
                Some(_) => VerifyStatus::Failed {
                    path: path.clone(),
                    code: "verify_expected_present_missing".to_owned(),
                },
                None => VerifyStatus::AbsentVerified { path: path.clone() },
            };
        };
        let Some(expected_digest) = expectation.expected_digest.as_ref() else {
            // Expected absent but still present.
            return VerifyStatus::Failed {
                path: path.clone(),
                code: "verify_expected_absent_present".to_owned(),
            };
        };
        let observed_strong = observed_etag
            .as_deref()
            .filter(|etag| !etag.starts_with("W/"));
        if expectation.expected_token.as_deref().is_some()
            && expectation.expected_token.as_deref() == observed_strong
        {
            return VerifyStatus::Verified {
                path: path.clone(),
                digest: expected_digest.clone(),
                remote_token: observed_etag.unwrap_or_else(String::new),
            };
        }
        // Token absent/weak/changed: only then stream the body and compare digests.
        match self.fetch_object(path) {
            Ok(Some((_bytes, digest, etag))) if digest.as_str() == expected_digest.as_str() => {
                VerifyStatus::Verified {
                    path: path.clone(),
                    digest,
                    remote_token: etag.unwrap_or_else(String::new),
                }
            }
            Ok(Some(_)) => VerifyStatus::Failed {
                path: path.clone(),
                code: "verify_digest_mismatch".to_owned(),
            },
            Ok(None) => VerifyStatus::Failed {
                path: path.clone(),
                code: "verify_expected_present_missing".to_owned(),
            },
            Err(error) => VerifyStatus::Failed {
                path: path.clone(),
                code: error.code().to_owned(),
            },
        }
    }
}

/// Outcome of a metadata validator probe (`PROPFIND` depth-0 on the object URL).
enum ObservedRemote {
    /// The path is absent remotely.
    Missing,
    /// The path exists; carries the observed `ETag` when the server returned one.
    Present { etag: Option<String> },
}

/// A fetched remote object: body bytes, the digest computed while streaming, and the `ETag`.
type FetchedObject = (Vec<u8>, ContentDigest, Option<String>);

/// Types a `WebDAV` `ETag` header into the validator lattice: `W/"…"` weak validators can never
/// drive conditional writes.
fn etag_validator(etag: Option<&str>) -> RemoteValidator {
    match etag {
        Some(value) if value.starts_with("W/") => RemoteValidator::Weak(value.to_owned()),
        Some(value) => RemoteValidator::Strong(value.to_owned()),
        None => RemoteValidator::Absent,
    }
}

impl<S: WebDavObjectSource> WebDavAdapter<S> {
    fn discover_partitions(
        &self,
        prefixes: &[&str],
    ) -> Result<Vec<crate::SyncPartition>, LomoError> {
        let endpoint = self.transport.endpoint();
        let mut partitions = BTreeSet::new();
        for &prefix in prefixes {
            let directory = endpoint.resolve_path(prefix)?;
            let body = match self.transport.propfind(&directory, 1) {
                Ok(body) => body,
                Err(error) if !prefix.is_empty() && error.code() == "webdav_not_found" => continue,
                Err(error) => return Err(error),
            };
            visit_multistatus(endpoint, BufReader::new(body), |resource| {
                if resource.is_directory {
                    if let Some(partition) = crate::SyncPartition::from_discovered_directory(
                        prefix,
                        &resource.relative_path,
                    )? {
                        partitions.insert(partition);
                    }
                } else {
                    crate::partition::check_discovered_file(prefix, &resource.relative_path)?;
                }
                Ok(())
            })?;
        }
        Ok(partitions.into_iter().collect())
    }
}

impl<S: WebDavObjectSource> RemoteSyncPort for WebDavAdapter<S> {
    fn list_remote(&self) -> Result<RemoteSnapshot, LomoError> {
        let listing = RemoteListingStream::collect(|visit| {
            self.visit_pages_under(
                self.transport.endpoint().url(),
                MAX_WEBDAV_SNAPSHOT_ENTRIES,
                visit,
            )
        })?;
        RemoteSnapshot::new(
            listing.overall_completeness,
            listing.pages.into_iter().flatten().collect(),
        )
    }

    fn list_remote_pages(&self) -> Result<RemoteListingStream, LomoError> {
        RemoteListingStream::collect(|visit| self.visit_remote_pages(visit))
    }

    fn visit_remote_pages(
        &self,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        self.visit_pages_under(self.transport.endpoint().url(), usize::MAX, visit)
    }

    fn discover_remote_partitions(&self) -> Result<Vec<crate::SyncPartition>, LomoError> {
        self.discover_partitions(&["", "images/", "voice/", "media/"])
    }

    fn discover_remote_media_partitions(&self) -> Result<Vec<crate::SyncPartition>, LomoError> {
        self.discover_partitions(&["images/", "voice/", "media/"])
    }

    fn list_remote_partition_pages(
        &self,
        partition: &crate::SyncPartition,
    ) -> Result<RemoteListingStream, LomoError> {
        RemoteListingStream::collect(|visit| self.visit_remote_partition_pages(partition, visit))
    }

    fn visit_remote_partition_pages(
        &self,
        partition: &crate::SyncPartition,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        self.visit_pages_under(
            &self.transport.endpoint().resolve_path(partition.prefix())?,
            usize::MAX,
            visit,
        )
    }

    fn remote_capabilities(&self) -> Result<RemoteCapabilities, LomoError> {
        if let Ok(guard) = self.capabilities.lock()
            && let Some(caps) = *guard
        {
            return Ok(caps);
        }
        let caps = self.transport.probe_capabilities()?;
        if let Ok(mut guard) = self.capabilities.lock() {
            *guard = Some(caps);
        }
        Ok(caps)
    }

    fn publish(&self, batch: &PreparedRemoteBatch) -> Result<PublishReceipt, LomoError> {
        if batch.atomicity != BatchAtomicity::PerPath {
            return Err(validation(
                "webdav_batch_atomicity",
                "webdav adapter only executes PerPath batches",
            ));
        }
        // Capability edge enforcement: conditional intents are refused when the probed
        // remote cannot honour them — never rely on server leniency mid-batch.
        crate::pipeline::require_remote_capabilities(&batch.intents, self.remote_capabilities()?)?;
        let mut path_results = Vec::with_capacity(batch.intents.len());
        // Only successful parent observations in this publish are reusable. A later batch
        // re-observes parents; failures never seed the set and every PUT retains its CAS.
        let mut observed_parents = BTreeSet::new();
        for intent in &batch.intents {
            match intent {
                ProviderNeutralIntent::EnsurePresent {
                    path,
                    digest,
                    expected_remote_token,
                } => {
                    let status = self.publish_ensure_present(
                        path,
                        digest,
                        expected_remote_token.as_deref(),
                        &mut observed_parents,
                    );
                    path_results.push((path.clone(), status));
                }
                ProviderNeutralIntent::EnsureAbsent {
                    path,
                    expected_remote_token,
                } => {
                    let status = self.publish_ensure_absent(path, expected_remote_token);
                    path_results.push((path.clone(), status));
                }
                ProviderNeutralIntent::PullPresent { path, .. }
                | ProviderNeutralIntent::OpenConflict { path, .. }
                | ProviderNeutralIntent::ReportUnrecognized { path }
                | ProviderNeutralIntent::Hold { path, .. } => {
                    path_results.push((path.clone(), PathPublishStatus::Skipped));
                }
            }
        }
        Ok(PublishReceipt { path_results })
    }

    fn verify(&self, expectations: &[VerifyExpectation]) -> Result<VerifiedRemoteState, LomoError> {
        let results = expectations
            .iter()
            .map(|expectation| self.verify_expectation(expectation))
            .collect();
        Ok(VerifiedRemoteState { results })
    }

    fn resolve_remote_object(
        &self,
        path: &SyncPath,
    ) -> Result<Option<RemoteResolvedObject>, LomoError> {
        Ok(self
            .fetch_object(path)?
            .map(|(body, digest, _etag)| RemoteResolvedObject { digest, body }))
    }

    fn load_object(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Option<Vec<u8>>, LomoError> {
        match self.fetch_object(path)? {
            Some((bytes, digest, _etag)) => {
                if digest.as_str() != expected_digest.as_str() {
                    return Err(validation(
                        "webdav_object_digest_mismatch",
                        "webdav object digest does not match the conflict candidate digest",
                    ));
                }
                Ok(Some(bytes))
            }
            None => Ok(None),
        }
    }
}

/// Convenience constructor using a filesystem temp directory path.
///
/// # Errors
///
/// Endpoint / credential / transport construction errors.
pub fn connect_map_source(
    endpoint_url: &str,
    username: &str,
    password: &str,
    temp_dir: &Path,
    objects: MapObjectSource,
    timeout: Duration,
) -> Result<WebDavAdapter<MapObjectSource>, LomoError> {
    let endpoint = WebDavEndpoint::parse(endpoint_url)?;
    let credentials = WebDavCredentials::new(username, password)?;
    WebDavAdapter::connect(endpoint, credentials, temp_dir, objects, timeout)
}

/// Production object source: loads user file bytes from the Direct workspace filesystem.
///
/// Digest is verified against the intent before publish. Never invents bodies; missing path fails closed.
#[derive(Clone, Debug)]
pub struct WorkspaceFileObjectSource {
    workspace_root: PathBuf,
}

impl WorkspaceFileObjectSource {
    /// Builds a workspace-rooted object source.
    #[must_use]
    pub fn new(workspace_root: impl Into<PathBuf>) -> Self {
        Self {
            workspace_root: workspace_root.into(),
        }
    }
}

impl WebDavObjectSource for WorkspaceFileObjectSource {
    fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError> {
        load_workspace_file_bytes(&self.workspace_root, path, expected_digest)
    }
}

fn load_workspace_file_bytes(
    workspace_root: &Path,
    path: &SyncPath,
    expected_digest: &ContentDigest,
) -> Result<Vec<u8>, LomoError> {
    let absolute = workspace_root.join(path.as_str());
    let bytes =
        lomo_core::read_bounded(&absolute, MAX_WEBDAV_OBJECT_BYTES as u64).map_err(|error| {
            match error {
                lomo_core::BoundedReadError::ExceedsLimit { .. } => resource_limit(
                    "workspace_object_source_too_large",
                    "workspace object source exceeds the 32 MiB object bound",
                ),
                lomo_core::BoundedReadError::Io(err) => validation(
                    "workspace_object_source_missing",
                    &format!(
                        "workspace object source cannot read {}: {err}",
                        path.as_str()
                    ),
                ),
            }
        })?;
    let digest = lomo_core::hex_encode(&Sha256::digest(&bytes));
    if digest != expected_digest.as_str() {
        return Err(validation(
            "workspace_object_source_digest_mismatch",
            "workspace object source digest does not match the ensure-present intent",
        ));
    }
    Ok(bytes)
}

/// Connects a production `WebDAV` adapter over workspace file object source.
///
/// # Errors
///
/// Endpoint / credential / transport construction errors.
pub fn connect_workspace_webdav(
    endpoint_url: &str,
    username: &str,
    password: &str,
    temp_dir: &Path,
    objects: WorkspaceFileObjectSource,
    timeout: Duration,
) -> Result<WebDavAdapter<WorkspaceFileObjectSource>, LomoError> {
    let endpoint = WebDavEndpoint::parse(endpoint_url)?;
    let credentials = WebDavCredentials::new(username, password)?;
    WebDavAdapter::connect(endpoint, credentials, temp_dir, objects, timeout)
}
