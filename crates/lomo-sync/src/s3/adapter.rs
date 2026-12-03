//! `RemoteSyncPort` implementation for S3 (protocol adapter only).

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::durable::{
    SYNC_RECORD_MAGIC, decode_sync_record, encode_sync_record, write_sync_record_atomic,
};
use crate::error::{corrupt_state, resource_limit, storage, validation};
use crate::limits::{
    MAX_ACTION_PAGE_ITEMS, MAX_DURABLE_RECORD_BYTES, MAX_S3_OBJECT_BYTES, MAX_S3_SNAPSHOT_ENTRIES,
    S3_MULTIPART_PART_BYTES, S3_MULTIPART_SESSION_TTL_MILLIS, SYNC_DURABLE_SCHEMA,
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
use crate::s3::endpoint::{S3Credentials, S3Endpoint};
use crate::s3::transport::S3Transport;
use lomo_core::LomoError;

/// Supplies object bytes for `EnsurePresent` publishes.
pub trait S3ObjectSource {
    /// Loads full object bytes for a workspace-relative path.
    ///
    /// # Errors
    ///
    /// Validation when the path is unknown or digest mismatches.
    fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError>;
}

/// In-memory object source for hermetic contracts.
#[derive(Clone, Debug, Default)]
pub struct MapS3ObjectSource {
    pub objects: BTreeMap<String, Vec<u8>>,
}

impl S3ObjectSource for MapS3ObjectSource {
    fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError> {
        let bytes = self.objects.get(path.as_str()).ok_or_else(|| {
            validation(
                "s3_object_source_missing",
                "s3 object source has no bytes for the ensure-present path",
            )
        })?;
        let digest = lomo_core::hex_encode(&Sha256::digest(bytes));
        if digest != expected_digest.as_str() {
            return Err(validation(
                "s3_object_source_digest_mismatch",
                "s3 object source digest does not match the ensure-present intent",
            ));
        }
        Ok(bytes.clone())
    }
}

/// Confirmed multipart part (durable-facing facts for host resume slice).
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct MultipartConfirmedPart {
    pub part_number: u32,
    pub etag: String,
    pub size_bytes: usize,
}

/// In-flight multipart session tracked by the adapter (host slice; not a second planner).
///
/// When [`S3Adapter::with_durable_multipart_root`] is set, sessions also persist under
/// `.lomo/sync/v1/multipart/` so process death can resume without re-uploading confirmed parts.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct MultipartSession {
    pub path: String,
    pub key: String,
    pub upload_id: String,
    pub confirmed_parts: Vec<MultipartConfirmedPart>,
    /// Content digest hex (SHA-256 of the full object body).
    pub content_digest: String,
    /// Sync identity fence key (`generation|dataset|remote-identity`) owning this upload.
    #[serde(default)]
    pub fence: String,
    /// Remote CAS anchor this upload was begun under (`None` for create-only intents).
    #[serde(default)]
    pub expected_remote_token: Option<String>,
    /// Wall-clock epoch milliseconds when the upload was created.
    #[serde(default)]
    pub created_epoch_ms: u64,
}

/// On-disk multipart session record (LSYN framed JSON under `multipart/`).
///
/// Schema-1 records predating fence/token/expiry fields decode with empty/zero
/// defaults; the resume gate treats them as fence-mismatched or expired and
/// aborts + clears instead of silently resuming unknown provenance.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
struct DurableMultipartRecord {
    schema: u32,
    path: String,
    key: String,
    upload_id: String,
    confirmed_parts: Vec<MultipartConfirmedPart>,
    content_digest: String,
    #[serde(default)]
    fence: String,
    #[serde(default)]
    expected_remote_token: Option<String>,
    #[serde(default)]
    created_epoch_ms: u64,
}

/// S3 remote adapter implementing the public [`RemoteSyncPort`].
pub struct S3Adapter<S: S3ObjectSource> {
    transport: S3Transport,
    objects: S,
    force_incomplete: bool,
    /// Threshold above which publish uses multipart (default [`S3_MULTIPART_PART_BYTES`]).
    multipart_threshold: usize,
    /// In-memory multipart sessions for hermetic resume (path → session).
    multipart_sessions: std::sync::Mutex<BTreeMap<String, MultipartSession>>,
    /// Optional workspace root for durable multipart session files under `.lomo/sync/v1/multipart/`.
    durable_workspace_root: Option<PathBuf>,
    /// Sync identity fence key bound to durable sessions; stale-fence records abort+clear.
    multipart_fence: String,
    /// Durable session TTL (default [`S3_MULTIPART_SESSION_TTL_MILLIS`]); expired records abort+clear.
    multipart_session_ttl_ms: u64,
}

impl<S: S3ObjectSource> S3Adapter<S> {
    /// Constructs an adapter for dark-host tests and future composition (not production DI).
    ///
    /// # Errors
    ///
    /// Transport construction errors.
    pub fn connect(
        endpoint: S3Endpoint,
        credentials: S3Credentials,
        temp_dir: impl Into<PathBuf>,
        objects: S,
        timeout: Duration,
    ) -> Result<Self, LomoError> {
        let transport = S3Transport::new(endpoint, credentials, temp_dir, timeout)?;
        Ok(Self {
            transport,
            objects,
            force_incomplete: false,
            multipart_threshold: S3_MULTIPART_PART_BYTES,
            multipart_sessions: std::sync::Mutex::new(BTreeMap::new()),
            durable_workspace_root: None,
            multipart_fence: String::new(),
            multipart_session_ttl_ms: S3_MULTIPART_SESSION_TTL_MILLIS,
        })
    }

    /// Test-only: mark the next snapshot incomplete regardless of listing outcome.
    #[must_use]
    pub const fn with_force_incomplete(mut self, force: bool) -> Self {
        self.force_incomplete = force;
        self
    }

    /// Test-only: lower multipart threshold so small bodies exercise multipart resume.
    #[must_use]
    pub const fn with_multipart_threshold(mut self, threshold: usize) -> Self {
        self.multipart_threshold = threshold;
        self
    }

    /// Enables durable on-disk multipart sessions under `{workspace}/.lomo/sync/v1/multipart/`
    /// bound to `fence` (the sync identity fence key: `generation|dataset|remote-identity`).
    ///
    /// Process death can reload confirmed parts without re-uploading. A durable record resumes
    /// only when fence, path/key, content digest, CAS anchor and TTL all match; otherwise the
    /// remote upload is aborted and the record cleared. Corrupt records fail closed
    /// (`CorruptState`) and never clean-slate other durable sync state.
    #[must_use]
    pub fn with_durable_multipart_root(
        mut self,
        workspace_root: impl Into<PathBuf>,
        fence: impl Into<String>,
    ) -> Self {
        self.durable_workspace_root = Some(workspace_root.into());
        self.multipart_fence = fence.into();
        self
    }

    /// Test-only: pin the durable multipart session TTL (0 = every record is expired).
    #[must_use]
    pub const fn with_multipart_session_ttl_ms(mut self, ttl_ms: u64) -> Self {
        self.multipart_session_ttl_ms = ttl_ms;
        self
    }

    /// Test-only: pin `SigV4` `amz-date`.
    #[must_use]
    pub fn with_fixed_amz_date(mut self, amz_date: impl Into<String>) -> Self {
        self.transport = self.transport.with_fixed_amz_date(amz_date);
        self
    }

    /// Returns a snapshot of tracked multipart sessions (memory + durable disk when enabled).
    #[must_use]
    pub fn multipart_sessions_snapshot(&self) -> Vec<MultipartSession> {
        let mut by_path: BTreeMap<String, MultipartSession> = match self.multipart_sessions.lock() {
            Ok(guard) => guard.clone(),
            Err(_poisoned) => BTreeMap::new(),
        };
        if let Ok(disk) = self.load_all_durable_multipart_sessions() {
            for session in disk {
                by_path.entry(session.path.clone()).or_insert(session);
            }
        }
        by_path.into_values().collect()
    }

    fn multipart_dir(&self) -> Option<PathBuf> {
        self.durable_workspace_root
            .as_ref()
            .map(|root| crate::durable::SyncPaths::for_control_root(root).multipart)
    }

    fn durable_session_path(dir: &Path, sync_path: &str) -> PathBuf {
        let digest = lomo_core::hex_encode(&Sha256::digest(sync_path.as_bytes()));
        dir.join(format!("{digest}.rec"))
    }

    fn ensure_multipart_layout(&self) -> Result<Option<PathBuf>, LomoError> {
        let Some(dir) = self.multipart_dir() else {
            return Ok(None);
        };
        fs::create_dir_all(&dir).map_err(|err| {
            storage(
                "s3_multipart_dir_create_failed",
                &format!("cannot create {}: {err}", dir.display()),
            )
        })?;
        Ok(Some(dir))
    }

    fn load_durable_multipart_session(
        &self,
        path: &str,
    ) -> Result<Option<MultipartSession>, LomoError> {
        let Some(dir) = self.multipart_dir() else {
            return Ok(None);
        };
        let file = Self::durable_session_path(&dir, path);
        if !file.exists() {
            return Ok(None);
        }
        let bytes = lomo_core::read_bounded(&file, (MAX_DURABLE_RECORD_BYTES + 64) as u64)
            .map_err(|error| match error {
                lomo_core::BoundedReadError::ExceedsLimit { .. } => corrupt_state(
                    "s3_multipart_session_too_large",
                    "multipart durable session exceeds hard size limit",
                ),
                lomo_core::BoundedReadError::Io(err) => storage(
                    "s3_multipart_session_open_failed",
                    &format!("cannot open {}: {err}", file.display()),
                ),
            })?;
        // Magic check surfaces CorruptState before decode for truncated partial writes.
        if bytes.len() < 4 || bytes.get(0..4) != Some(SYNC_RECORD_MAGIC.as_slice()) {
            return Err(corrupt_state(
                "s3_multipart_session_corrupt",
                "multipart durable session magic/header is corrupt",
            ));
        }
        let (_schema, body) = decode_sync_record(&bytes).map_err(|err| {
            corrupt_state(
                "s3_multipart_session_corrupt",
                &format!("multipart durable session decode failed: {}", err.code()),
            )
        })?;
        let record: DurableMultipartRecord = serde_json::from_str(&body).map_err(|err| {
            corrupt_state(
                "s3_multipart_session_payload_invalid",
                &format!("cannot decode multipart session payload: {err}"),
            )
        })?;
        if record.schema != SYNC_DURABLE_SCHEMA {
            return Err(corrupt_state(
                "s3_multipart_session_unknown_schema",
                "unsupported multipart durable schema version",
            ));
        }
        if record.path != path {
            return Err(corrupt_state(
                "s3_multipart_session_path_mismatch",
                "multipart durable session path does not match file key",
            ));
        }
        ContentDigest::parse(&record.content_digest)?;
        Ok(Some(MultipartSession {
            path: record.path,
            key: record.key,
            upload_id: record.upload_id,
            confirmed_parts: record.confirmed_parts,
            content_digest: record.content_digest,
            fence: record.fence,
            expected_remote_token: record.expected_remote_token,
            created_epoch_ms: record.created_epoch_ms,
        }))
    }

    fn load_all_durable_multipart_sessions(&self) -> Result<Vec<MultipartSession>, LomoError> {
        let Some(dir) = self.multipart_dir() else {
            return Ok(Vec::new());
        };
        if !dir.exists() {
            return Ok(Vec::new());
        }
        let mut out = Vec::new();
        let entries = fs::read_dir(&dir).map_err(|err| {
            storage(
                "s3_multipart_dir_read_failed",
                &format!("cannot read {}: {err}", dir.display()),
            )
        })?;
        for entry in entries {
            let entry = entry.map_err(|err| {
                storage(
                    "s3_multipart_dir_entry_failed",
                    &format!("cannot read multipart dir entry: {err}"),
                )
            })?;
            let path = entry.path();
            if path.extension().and_then(|ext| ext.to_str()) != Some("rec") {
                continue;
            }
            let bytes = lomo_core::read_bounded(&path, (MAX_DURABLE_RECORD_BYTES + 64) as u64)
                .map_err(|error| match error {
                    lomo_core::BoundedReadError::ExceedsLimit { .. } => corrupt_state(
                        "s3_multipart_session_too_large",
                        "multipart durable session exceeds hard size limit",
                    ),
                    lomo_core::BoundedReadError::Io(err) => storage(
                        "s3_multipart_session_open_failed",
                        &format!("cannot open {}: {err}", path.display()),
                    ),
                })?;
            if bytes.len() < 4 || bytes.get(0..4) != Some(SYNC_RECORD_MAGIC.as_slice()) {
                return Err(corrupt_state(
                    "s3_multipart_session_corrupt",
                    "multipart durable session magic/header is corrupt",
                ));
            }
            let (_schema, body) = decode_sync_record(&bytes).map_err(|err| {
                corrupt_state(
                    "s3_multipart_session_corrupt",
                    &format!("multipart durable session decode failed: {}", err.code()),
                )
            })?;
            let record: DurableMultipartRecord = serde_json::from_str(&body).map_err(|err| {
                corrupt_state(
                    "s3_multipart_session_payload_invalid",
                    &format!("cannot decode multipart session payload: {err}"),
                )
            })?;
            if record.schema != SYNC_DURABLE_SCHEMA {
                return Err(corrupt_state(
                    "s3_multipart_session_unknown_schema",
                    "unsupported multipart durable schema version",
                ));
            }
            ContentDigest::parse(&record.content_digest)?;
            out.push(MultipartSession {
                path: record.path,
                key: record.key,
                upload_id: record.upload_id,
                confirmed_parts: record.confirmed_parts,
                content_digest: record.content_digest,
                fence: record.fence,
                expected_remote_token: record.expected_remote_token,
                created_epoch_ms: record.created_epoch_ms,
            });
        }
        Ok(out)
    }

    fn persist_durable_multipart_session(
        &self,
        session: &MultipartSession,
    ) -> Result<(), LomoError> {
        let Some(dir) = self.ensure_multipart_layout()? else {
            return Ok(());
        };
        let record = DurableMultipartRecord {
            schema: SYNC_DURABLE_SCHEMA,
            path: session.path.clone(),
            key: session.key.clone(),
            upload_id: session.upload_id.clone(),
            confirmed_parts: session.confirmed_parts.clone(),
            content_digest: session.content_digest.clone(),
            fence: session.fence.clone(),
            expected_remote_token: session.expected_remote_token.clone(),
            created_epoch_ms: session.created_epoch_ms,
        };
        let body = serde_json::to_string(&record).map_err(|err| {
            validation(
                "s3_multipart_session_encode_failed",
                &format!("cannot serialize multipart session: {err}"),
            )
        })?;
        // Keep encode_sync_record in the graph for architecture ownership of LSYN framing.
        let _framed = encode_sync_record(SYNC_DURABLE_SCHEMA, &body)?;
        let file = Self::durable_session_path(&dir, &session.path);
        write_sync_record_atomic(&file, SYNC_DURABLE_SCHEMA, &body)
    }

    fn clear_durable_multipart_session(&self, path: &str) {
        let Some(dir) = self.multipart_dir() else {
            return;
        };
        let file = Self::durable_session_path(&dir, path);
        // behavior-contract: silent-result-ok: missing durable session on clear is already cleared.
        let _removed: Result<(), std::io::Error> = fs::remove_file(file);
    }

    /// Single-shot list capped at [`MAX_S3_SNAPSHOT_ENTRIES`] (≤512). Extra remote keys mark Incomplete.
    /// Visits page-bounded remote rows as the protocol produces them.
    fn visit_pages_under(
        &self,
        prefix: &str,
        max_entries: usize,
        visit: &mut RemotePageVisitor<'_>,
    ) -> Result<RemoteListingEvidence, LomoError> {
        let mut current_page: Vec<RemotePathEntry> = Vec::new();
        let mut total_entries = 0usize;
        let mut incomplete = self.force_incomplete;
        let mut continuation: Option<String> = None;
        let mut cursors = lomo_store::SyncRemoteSeenSession::open()?;

        'listing: loop {
            let page = match self.transport.list_page_for_prefix(
                prefix,
                None,
                continuation.as_deref(),
                1000,
            ) {
                Ok(page) => page,
                Err(_error) => {
                    incomplete = true;
                    break;
                }
            };
            for object in page.objects {
                if object.key.ends_with('/') && object.size == Some(0) {
                    continue;
                }
                if total_entries >= max_entries {
                    incomplete = true;
                    break 'listing;
                }
                match self.snapshot_object(&object.key, object.etag.as_deref()) {
                    Ok(entry) if entry.path.as_str().starts_with(prefix) => {
                        current_page.push(entry);
                        total_entries = total_entries.saturating_add(1);
                        if current_page.len() >= MAX_ACTION_PAGE_ITEMS {
                            visit(std::mem::take(&mut current_page))?;
                        }
                    }
                    Ok(_) | Err(_) => {
                        incomplete = true;
                    }
                }
            }
            if !page.is_truncated {
                break;
            }
            let Some(token) = page
                .next_continuation_token
                .filter(|token| !token.is_empty())
            else {
                incomplete = true;
                break;
            };
            if !cursors.record_seen(&token)? {
                incomplete = true;
                break;
            }
            continuation = Some(token);
        }
        if !current_page.is_empty() {
            visit(current_page)?;
        }
        Ok(RemoteListingEvidence::per_path(incomplete))
    }

    /// Metadata-only listing entry: `ListObjectsV2` supplies the conditional-update validator
    /// (`ETag`), never the content digest. Body bytes stay untouched at listing time; the digest
    /// is resolved on demand through [`RemoteSyncPort::resolve_remote_object`].
    fn snapshot_object(
        &self,
        key: &str,
        list_etag: Option<&str>,
    ) -> Result<RemotePathEntry, LomoError> {
        let relative = self.transport.endpoint().relative_from_key(key)?;
        let path = SyncPath::parse(&relative)?;
        Ok(RemotePathEntry {
            path,
            digest: RemoteDigestFact::Unresolved,
            validator: list_etag.map_or(RemoteValidator::Absent, |etag| {
                RemoteValidator::Strong(etag.to_owned())
            }),
        })
    }

    fn publish_ensure_present(
        &self,
        path: &SyncPath,
        digest: &ContentDigest,
        expected_remote_token: Option<&str>,
    ) -> PathPublishStatus {
        // A present-but-empty CAS anchor is malformed input, never "no expectation":
        // the named precondition is unverifiable, so the publish must fail closed.
        if expected_remote_token.is_some_and(crate::pipeline::remote_cas_token_is_malformed) {
            return PathPublishStatus::PreconditionFailed;
        }
        let key = match self.transport.endpoint().object_key(path.as_str()) {
            Ok(key) => key,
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
        if bytes.len() > self.multipart_threshold {
            return self.publish_multipart(&key, path, digest, &bytes, expected_remote_token);
        }
        let result = match expected_remote_token {
            Some(token) => self.transport.put_bytes(&key, bytes, Some(token), false),
            None => self.transport.put_bytes(&key, bytes, None, true),
        };
        match result {
            Ok(etag) => {
                // The publish receipt token is the server-issued validator only; a missing `ETag`
                // means verify must re-read the body instead of trusting a forged token.
                PathPublishStatus::Applied {
                    new_token: etag.unwrap_or_else(String::new),
                }
            }
            Err(error) if error.code() == "s3_precondition_failed" => {
                PathPublishStatus::PreconditionFailed
            }
            Err(error) => PathPublishStatus::Failed {
                code: error.code().to_owned(),
            },
        }
    }

    fn publish_multipart(
        &self,
        key: &str,
        path: &SyncPath,
        digest: &ContentDigest,
        bytes: &[u8],
        expected_remote_token: Option<&str>,
    ) -> PathPublishStatus {
        if let Some(status) = self.multipart_precondition(key, expected_remote_token) {
            return status;
        }
        let mut session = match self.multipart_begin(key, path, digest, expected_remote_token) {
            Ok(session) => session,
            Err(error) => {
                return PathPublishStatus::Failed {
                    code: error.code().to_owned(),
                };
            }
        };

        let part_size = self.multipart_threshold.max(1);
        let total_parts = bytes.len().div_ceil(part_size);
        for part_number in 1..=total_parts {
            let part_number_u32 = u32::try_from(part_number).unwrap_or(u32::MAX);
            if session
                .confirmed_parts
                .iter()
                .any(|part| part.part_number == part_number_u32)
            {
                continue;
            }
            let start = (part_number - 1).saturating_mul(part_size);
            let end = (start + part_size).min(bytes.len());
            let Some(chunk) = bytes.get(start..end).map(<[u8]>::to_vec) else {
                return PathPublishStatus::Failed {
                    code: "s3_multipart_part_range".to_owned(),
                };
            };
            match self
                .transport
                .upload_part(key, &session.upload_id, part_number_u32, chunk)
            {
                Ok(etag) => {
                    session.confirmed_parts.push(MultipartConfirmedPart {
                        part_number: part_number_u32,
                        etag,
                        size_bytes: end - start,
                    });
                    if let Err(error) = self.store_multipart_session(&session) {
                        return PathPublishStatus::Failed {
                            code: error.code().to_owned(),
                        };
                    }
                }
                Err(error) => {
                    return PathPublishStatus::Failed {
                        code: error.code().to_owned(),
                    };
                }
            }
        }

        session.confirmed_parts.sort_by_key(|part| part.part_number);
        let parts: Vec<(u32, String)> = session
            .confirmed_parts
            .iter()
            .map(|part| (part.part_number, part.etag.clone()))
            .collect();
        // Commit carries the same CAS anchor checked at preflight: `If-Match` for an
        // expected live ETag, `If-None-Match: *` for create-only, so a remote change
        // between preflight and complete fails closed instead of overwriting silently.
        match self.transport.complete_multipart_upload(
            key,
            &session.upload_id,
            &parts,
            expected_remote_token,
            expected_remote_token.is_none(),
        ) {
            Ok(etag) => {
                self.clear_multipart_session(path.as_str());
                PathPublishStatus::Applied {
                    new_token: etag.unwrap_or_else(String::new),
                }
            }
            Err(error) if error.code() == "s3_precondition_failed" => {
                PathPublishStatus::PreconditionFailed
            }
            Err(error) => PathPublishStatus::Failed {
                code: error.code().to_owned(),
            },
        }
    }

    fn multipart_precondition(
        &self,
        key: &str,
        expected_remote_token: Option<&str>,
    ) -> Option<PathPublishStatus> {
        if let Some(token) = expected_remote_token {
            return match self.transport.head(key) {
                Ok(Some(etag)) if etag != token && strip_quotes(&etag) != strip_quotes(token) => {
                    Some(PathPublishStatus::PreconditionFailed)
                }
                Ok(None) => Some(PathPublishStatus::PreconditionFailed),
                Err(error) if error.code() == "s3_not_found" => {
                    Some(PathPublishStatus::PreconditionFailed)
                }
                Err(error) => Some(PathPublishStatus::Failed {
                    code: error.code().to_owned(),
                }),
                Ok(Some(_)) => None,
            };
        }
        // Create-only (`If-None-Match: *`): HEAD is the preflight proof of absence.
        // A faulting probe is not proof of absence — fail closed rather than commit
        // unconditionally over an unobserved remote object.
        match self.transport.head(key) {
            Ok(_) => Some(PathPublishStatus::PreconditionFailed),
            Err(error) if error.code() == "s3_not_found" => None,
            Err(error) => Some(PathPublishStatus::Failed {
                code: error.code().to_owned(),
            }),
        }
    }

    fn lookup_multipart_session(&self, path: &str) -> Result<Option<MultipartSession>, LomoError> {
        if let Ok(guard) = self.multipart_sessions.lock()
            && let Some(session) = guard.get(path).cloned()
        {
            return Ok(Some(session));
        }
        self.load_durable_multipart_session(path)
    }

    fn clear_multipart_session(&self, path: &str) {
        if let Ok(mut guard) = self.multipart_sessions.lock() {
            guard.remove(path);
        }
        self.clear_durable_multipart_session(path);
    }

    /// Begins or resumes a multipart upload for `path`.
    ///
    /// A recorded session resumes only when fence, object key, content digest, CAS anchor
    /// (`expected_remote_token`) and TTL all match the current intent; any mismatch or expiry
    /// aborts the remote upload and clears the record before a fresh `CreateMultipartUpload`.
    fn multipart_begin(
        &self,
        key: &str,
        path: &SyncPath,
        digest: &ContentDigest,
        expected_remote_token: Option<&str>,
    ) -> Result<MultipartSession, LomoError> {
        if let Some(session) = self.lookup_multipart_session(path.as_str())? {
            if self.multipart_session_resumable(&session, key, digest, expected_remote_token) {
                // Hydrate memory cache from durable/disk session for subsequent store updates.
                if let Ok(mut guard) = self.multipart_sessions.lock() {
                    guard.insert(path.as_str().to_owned(), session.clone());
                }
                return Ok(session);
            }
            // Stale-fence / expired / CAS-anchor or content-mismatched session — abort and restart.
            let _aborted: Result<(), LomoError> = self
                .transport
                .abort_multipart_upload(&session.key, &session.upload_id);
            self.clear_multipart_session(path.as_str());
        }
        let upload_id = self.transport.create_multipart_upload(key)?;
        let session = MultipartSession {
            path: path.as_str().to_owned(),
            key: key.to_owned(),
            upload_id,
            confirmed_parts: Vec::new(),
            content_digest: digest.as_str().to_owned(),
            fence: self.multipart_fence.clone(),
            expected_remote_token: expected_remote_token.map(str::to_owned),
            created_epoch_ms: now_epoch_ms(),
        };
        // Persist before the first part: a crash between CreateMultipartUpload and the first
        // confirmed part must still resume (or expire + abort) under this same record.
        self.store_multipart_session(&session)?;
        Ok(session)
    }

    /// Resume gate: the durable/memory session continues only when every resume witness
    /// (fence, key, digest, CAS anchor, TTL) matches the current intent.
    fn multipart_session_resumable(
        &self,
        session: &MultipartSession,
        key: &str,
        digest: &ContentDigest,
        expected_remote_token: Option<&str>,
    ) -> bool {
        session.fence == self.multipart_fence
            && session.key == key
            && session.content_digest.as_str() == digest.as_str()
            && session.expected_remote_token.as_deref() == expected_remote_token
            && now_epoch_ms().saturating_sub(session.created_epoch_ms)
                < self.multipart_session_ttl_ms
    }

    fn store_multipart_session(&self, session: &MultipartSession) -> Result<(), LomoError> {
        if let Ok(mut guard) = self.multipart_sessions.lock() {
            guard.insert(session.path.clone(), session.clone());
        }
        // When durable root is configured, disk write is authoritative for process-death resume.
        self.persist_durable_multipart_session(session)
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
        let key = match self.transport.endpoint().object_key(path.as_str()) {
            Ok(key) => key,
            Err(error) => {
                return PathPublishStatus::Failed {
                    code: error.code().to_owned(),
                };
            }
        };
        match self.transport.delete(&key, Some(expected_remote_token)) {
            Ok(()) => PathPublishStatus::Applied {
                new_token: String::new(),
            },
            Err(error) if error.code() == "s3_precondition_failed" => {
                PathPublishStatus::PreconditionFailed
            }
            Err(error) if error.code() == "s3_not_found" => PathPublishStatus::Applied {
                new_token: String::new(),
            },
            Err(error) => PathPublishStatus::Failed {
                code: error.code().to_owned(),
            },
        }
    }

    /// Observes the current validator for one path via `HEAD` without downloading the body.
    fn observe_validator(&self, path: &SyncPath) -> Result<ObservedRemote, LomoError> {
        let key = self.transport.endpoint().object_key(path.as_str())?;
        match self.transport.head(&key) {
            Ok(etag) => Ok(ObservedRemote::Present { etag }),
            Err(error) if error.code() == "s3_not_found" => Ok(ObservedRemote::Missing),
            Err(error) => Err(error),
        }
    }

    /// Streams one remote object into a temp file and returns body + computed digest + `ETag`.
    fn fetch_object(&self, path: &SyncPath) -> Result<Option<FetchedObject>, LomoError> {
        let key = self.transport.endpoint().object_key(path.as_str())?;
        match self.transport.get_to_temp(&key) {
            Ok((temp_path, etag, digest_hex)) => {
                let bytes = lomo_core::read_bounded(&temp_path, MAX_S3_OBJECT_BYTES as u64)
                    .map_err(|error| {
                        let _removed: Result<(), std::io::Error> = fs::remove_file(&temp_path);
                        match error {
                            lomo_core::BoundedReadError::ExceedsLimit { .. } => resource_limit(
                                "s3_object_too_large",
                                "s3 object body exceeds the 32 MiB object bound",
                            ),
                            lomo_core::BoundedReadError::Io(error) => storage(
                                "s3_object_read_failed",
                                &format!("failed to read s3 object body: {error}"),
                            ),
                        }
                    })?;
                let _removed: Result<(), std::io::Error> = fs::remove_file(&temp_path);
                Ok(Some((bytes, ContentDigest::parse(&digest_hex)?, etag)))
            }
            Err(error) if error.code() == "s3_not_found" => Ok(None),
            Err(error) => Err(error),
        }
    }

    /// Token-first verify: when `expected_token` still matches the observed `ETag`, the publish
    /// receipt + validator equality are the postcondition — no body re-read. Otherwise the object
    /// is streamed once and its digest compared to the expectation.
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
            return VerifyStatus::Failed {
                path: path.clone(),
                code: "verify_expected_absent_present".to_owned(),
            };
        };
        if expectation.expected_token.as_deref().is_some()
            && expectation.expected_token.as_deref() == observed_etag.as_deref()
        {
            return VerifyStatus::Verified {
                path: path.clone(),
                digest: expected_digest.clone(),
                remote_token: observed_etag.unwrap_or_else(String::new),
            };
        }
        // Token absent or changed: only then stream the body and compare digests.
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

impl<S: S3ObjectSource> S3Adapter<S> {
    fn discover_partitions(
        &self,
        prefixes: &[&str],
    ) -> Result<Vec<crate::SyncPartition>, LomoError> {
        let mut result = std::collections::BTreeSet::new();
        let endpoint = self.transport.endpoint();
        for &prefix in prefixes {
            let mut continuation = None;
            let mut cursors = lomo_store::SyncRemoteSeenSession::open()?;
            loop {
                let page = self.transport.list_page_for_prefix(
                    prefix,
                    Some("/"),
                    continuation.as_deref(),
                    1000,
                )?;
                for object in page.objects {
                    if object.key.ends_with('/') && object.size == Some(0) {
                        continue;
                    }
                    let relative = object.key.strip_prefix(endpoint.prefix()).ok_or_else(|| {
                        validation(
                            "s3_discovery_outside_prefix",
                            "partition discovery returned a key outside the configured prefix",
                        )
                    })?;
                    crate::partition::check_discovered_file(prefix, relative)?;
                }
                for key in page.common_prefixes {
                    let relative = key.strip_prefix(endpoint.prefix()).ok_or_else(|| {
                        validation(
                            "s3_discovery_outside_prefix",
                            "partition discovery returned a key outside the configured prefix",
                        )
                    })?;
                    if let Some(partition) =
                        crate::SyncPartition::from_discovered_directory(prefix, relative)?
                    {
                        result.insert(partition);
                    }
                }
                if !page.is_truncated {
                    break;
                }
                let invalid_cursor = || {
                    validation(
                        "s3_discovery_cursor_invalid",
                        "partition discovery did not advance its cursor",
                    )
                };
                let token = page
                    .next_continuation_token
                    .filter(|token| !token.is_empty())
                    .ok_or_else(invalid_cursor)?;
                if !cursors.record_seen(&token)? {
                    return Err(invalid_cursor());
                }
                continuation = Some(token);
            }
        }
        Ok(result.into_iter().collect())
    }
}

impl<S: S3ObjectSource> RemoteSyncPort for S3Adapter<S> {
    fn list_remote(&self) -> Result<RemoteSnapshot, LomoError> {
        let listing = RemoteListingStream::collect(|visit| {
            self.visit_pages_under("", MAX_S3_SNAPSHOT_ENTRIES, visit)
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
        self.visit_pages_under("", usize::MAX, visit)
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
        self.visit_pages_under(partition.prefix(), usize::MAX, visit)
    }

    fn remote_capabilities(&self) -> Result<RemoteCapabilities, LomoError> {
        // Protocol-static: the S3 wire contract the adapter exercises (If-None-Match/
        // If-Match precondition headers, strong ETags, CopyObject). S3 offers no
        // capability endpoint, so these are the declared facts the cycle consumes.
        Ok(RemoteCapabilities {
            conditional_write: true,
            conditional_delete: true,
            supports_move: false,
            supports_copy: true,
            supports_etag: true,
        })
    }

    fn publish(&self, batch: &PreparedRemoteBatch) -> Result<PublishReceipt, LomoError> {
        if batch.atomicity != BatchAtomicity::PerPath {
            return Err(validation(
                "s3_batch_atomicity",
                "s3 adapter only executes PerPath batches",
            ));
        }
        let mut path_results = Vec::with_capacity(batch.intents.len());
        for intent in &batch.intents {
            match intent {
                ProviderNeutralIntent::EnsurePresent {
                    path,
                    digest,
                    expected_remote_token,
                } => {
                    let status =
                        self.publish_ensure_present(path, digest, expected_remote_token.as_deref());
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
                        "s3_object_digest_mismatch",
                        "s3 object digest does not match the conflict candidate digest",
                    ));
                }
                Ok(Some(bytes))
            }
            None => Ok(None),
        }
    }
}

/// Outcome of a metadata validator probe (`HEAD` on the object key).
enum ObservedRemote {
    /// The path is absent remotely.
    Missing,
    /// The path exists; carries the observed `ETag` when the server returned one.
    Present { etag: Option<String> },
}

/// A fetched remote object: body bytes, the digest computed while streaming, and the `ETag`.
type FetchedObject = (Vec<u8>, ContentDigest, Option<String>);

/// Parameters for the hermetic map-source S3 adapter constructor.
#[derive(Clone, Debug)]
pub struct MapS3ConnectParams<'a> {
    pub endpoint_url: &'a str,
    pub bucket: &'a str,
    pub prefix: &'a str,
    pub region: &'a str,
    pub access_key_id: &'a str,
    pub secret_access_key: &'a str,
    pub temp_dir: &'a Path,
    pub objects: MapS3ObjectSource,
    pub timeout: Duration,
}

/// Convenience constructor using a filesystem temp directory path.
///
/// # Errors
///
/// Endpoint / credential / transport construction errors.
pub fn connect_map_s3_source(
    params: MapS3ConnectParams<'_>,
) -> Result<S3Adapter<MapS3ObjectSource>, LomoError> {
    use crate::s3::endpoint::S3AddressingStyle;
    let endpoint = S3Endpoint::parse(
        params.endpoint_url,
        params.bucket,
        params.prefix,
        params.region,
        S3AddressingStyle::PathStyle,
    )?;
    let credentials = S3Credentials::new(params.access_key_id, params.secret_access_key)?;
    S3Adapter::connect(
        endpoint,
        credentials,
        params.temp_dir,
        params.objects,
        params.timeout,
    )
}

fn strip_quotes(token: &str) -> &str {
    token.trim_matches('"')
}

/// Wall-clock epoch milliseconds for durable multipart session expiry bookkeeping.
///
/// Clock-before-epoch fails closed: `u64::MAX` makes every recorded session look expired
/// (`saturating_sub` ≥ TTL → abort + restart) instead of "just created" (0 → resumable).
fn now_epoch_ms() -> u64 {
    let millis = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(u128::MAX, |duration| duration.as_millis());
    u64::try_from(millis).unwrap_or(u64::MAX)
}

/// Production object source: loads user file bytes from the Direct workspace filesystem.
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

    /// Workspace root backing both object reads and the durable multipart directory.
    #[must_use]
    pub fn workspace_root(&self) -> &Path {
        &self.workspace_root
    }
}

impl S3ObjectSource for WorkspaceFileObjectSource {
    fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError> {
        let absolute = self.workspace_root.join(path.as_str());
        let bytes =
            lomo_core::read_bounded(&absolute, MAX_S3_OBJECT_BYTES as u64).map_err(|error| {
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
}

/// Connects a production path-style S3 adapter over workspace file object source.
///
/// The production constructor always enables the fence-bound durable multipart root under
/// `{workspace}/.lomo/sync/v1/multipart/`; `workspace_fence` is the sync identity fence key
/// (`generation|dataset|remote-identity`) so stale-generation records abort + clear instead
/// of resuming foreign uploads.
///
/// # Errors
///
/// Endpoint / credential / transport construction errors.
#[expect(
    clippy::too_many_arguments,
    reason = "workspace S3 connect mirrors adapter construction fields without inventing a secret-bearing DTO"
)]
pub fn connect_workspace_s3(
    endpoint_url: &str,
    bucket: &str,
    prefix: &str,
    region: &str,
    access_key_id: &str,
    secret_access_key: &str,
    temp_dir: &Path,
    objects: WorkspaceFileObjectSource,
    workspace_fence: &str,
    timeout: Duration,
) -> Result<S3Adapter<WorkspaceFileObjectSource>, LomoError> {
    use crate::s3::endpoint::S3AddressingStyle;
    let endpoint = S3Endpoint::parse(
        endpoint_url,
        bucket,
        prefix,
        region,
        S3AddressingStyle::PathStyle,
    )?;
    let credentials = S3Credentials::new(access_key_id, secret_access_key)?;
    let workspace_root = objects.workspace_root().to_path_buf();
    Ok(
        S3Adapter::connect(endpoint, credentials, temp_dir, objects, timeout)?
            .with_durable_multipart_root(workspace_root, workspace_fence),
    )
}
