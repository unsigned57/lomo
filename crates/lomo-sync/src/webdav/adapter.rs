//! `RemoteSyncPort` implementation for `WebDAV` (protocol adapter only).

use crate::PublishObjectSource;
use std::collections::BTreeSet;
use std::io::BufReader;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Duration;

use url::Url;

use crate::error::{resource_limit, validation};
use crate::limits::{
    MAX_ACTION_PAGE_ITEMS, MAX_WEBDAV_SNAPSHOT_ENTRIES, MAX_WEBDAV_TRAVERSAL_DEPTH,
};
use crate::pipeline::{
    BatchAtomicity, ContentDigest, PathPublishStatus, PreparedRemoteBatch, PublishReceipt,
    RemoteDigestFact, RemotePathEntry, RemoteSnapshot, RemoteValidator, SyncPath,
    VerifiedRemoteState, VerifyExpectation,
};
use crate::ports::{
    RemoteCapabilities, RemoteListingEvidence, RemoteListingStream, RemotePageVisitor,
    RemoteResolvedObject, RemoteSyncPort,
};
use crate::remote_object::{self, Download};
use crate::webdav::endpoint::{WebDavCredentials, WebDavEndpoint};
use crate::webdav::multistatus::{MultistatusResource, visit_multistatus};
use crate::webdav::transport::WebDavTransport;
use lomo_core::LomoError;

/// `WebDAV` remote adapter implementing the public [`RemoteSyncPort`].
pub struct WebDavAdapter<S: PublishObjectSource> {
    transport: WebDavTransport,
    objects: S,
    /// Memoized capability probe for this adapter instance (one probe per cycle).
    capabilities: Mutex<Option<RemoteCapabilities>>,
}

impl<S: PublishObjectSource> WebDavAdapter<S> {
    /// Connects the remote transport to its local object source.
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
            capabilities: Mutex::new(None),
        })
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
        let mut incomplete = false;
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
    fn observe_validator(&self, path: &SyncPath) -> Result<Option<RemoteValidator>, LomoError> {
        let url = self.transport.endpoint().resolve_path(path.as_str())?;
        match self.transport.propfind(&url, 0) {
            Ok(body) => {
                let mut observed = None;
                visit_multistatus(
                    self.transport.endpoint(),
                    BufReader::new(body),
                    |resource| {
                        if resource.relative_path == path.as_str() {
                            observed = Some(etag_validator(resource.etag.as_deref()));
                        }
                        Ok(())
                    },
                )?;
                Ok(observed)
            }
            Err(error) if error.code() == "webdav_not_found" => Ok(None),
            Err(error) => Err(error),
        }
    }

    /// Streams one remote object into a temp file and returns body + computed digest + `ETag`.
    fn fetch_object(&self, path: &SyncPath) -> Result<Option<Download>, LomoError> {
        let url = self.transport.endpoint().resolve_path(path.as_str())?;
        match self.transport.get_to_temp(&url) {
            Ok(download) => Ok(Some(download)),
            Err(error) if error.code() == "webdav_not_found" => Ok(None),
            Err(error) => Err(error),
        }
    }
}

/// Types a `WebDAV` `ETag` header into the validator lattice: `W/"…"` weak validators can never
/// drive conditional writes.
fn etag_validator(etag: Option<&str>) -> RemoteValidator {
    match etag {
        Some(value) if value.starts_with("W/") => RemoteValidator::Weak(value.to_owned()),
        Some(value) => RemoteValidator::Strong(value.to_owned()),
        None => RemoteValidator::Absent,
    }
}

impl<S: PublishObjectSource> WebDavAdapter<S> {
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

impl<S: PublishObjectSource> RemoteSyncPort for WebDavAdapter<S> {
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
        self.discover_partitions(&["", "images/", "voice/", "media/"])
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
        // Reuse parent checks only within this batch. Every PUT still carries its precondition.
        let mut observed_parents = BTreeSet::new();
        Ok(remote_object::publish_paths(
            batch,
            |path, digest, token| {
                self.publish_ensure_present(path, digest, token, &mut observed_parents)
            },
            |path, token| self.publish_ensure_absent(path, token),
        ))
    }

    fn verify(&self, expectations: &[VerifyExpectation]) -> Result<VerifiedRemoteState, LomoError> {
        Ok(remote_object::verify_objects(
            expectations,
            |path| self.observe_validator(path),
            |path| self.fetch_object(path),
        ))
    }

    fn resolve_remote_object(
        &self,
        path: &SyncPath,
    ) -> Result<Option<RemoteResolvedObject>, LomoError> {
        remote_object::resolve_body(self.fetch_object(path)?, "webdav")
    }

    fn load_object(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Option<Vec<u8>>, LomoError> {
        remote_object::conflict_body(self.resolve_remote_object(path)?, expected_digest, "webdav")
    }
}

/// Connects a production `WebDAV` adapter over workspace file object source.
///
/// # Errors
///
/// Endpoint / credential / transport construction errors.
pub fn connect_workspace_webdav<S: PublishObjectSource>(
    endpoint_url: &str,
    username: &str,
    password: &str,
    temp_dir: &Path,
    objects: S,
    timeout: Duration,
) -> Result<WebDavAdapter<S>, LomoError> {
    let endpoint = WebDavEndpoint::parse(endpoint_url)?;
    let credentials = WebDavCredentials::new(username, password)?;
    WebDavAdapter::connect(endpoint, credentials, temp_dir, objects, timeout)
}
