//! Bounded downloads and per-path verification shared by the HTTP object stores.

use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use lomo_core::{LomoError, RetryDisposition};
use reqwest::blocking::Response;
use reqwest::header::HeaderMap;
use sha2::{Digest, Sha256};

use crate::error::{network, resource_limit, storage, validation};
use crate::limits::MAX_REMOTE_OBJECT_BYTES;
use crate::pipeline::{
    ContentDigest, PathPublishStatus, PreparedRemoteBatch, ProviderNeutralIntent, PublishReceipt,
    RemoteValidator, SyncPath, VerifiedRemoteState, VerifyExpectation, VerifyStatus,
};
use crate::ports::RemoteResolvedObject;

/// A download owns the staging file until its reader or verifier finishes.
pub type Download = (DownloadPath, Option<String>, ContentDigest);

/// A live GET owns only the file it exclusively created. Failed opens must never unlink a sibling.
#[derive(Debug)]
pub struct DownloadPath(PathBuf);

impl DownloadPath {
    fn create(dir: &Path, provider: &str) -> std::io::Result<(Self, File)> {
        static SEQUENCE: AtomicU64 = AtomicU64::new(0);
        let seq = SEQUENCE.fetch_add(1, Ordering::Relaxed);
        let pid = std::process::id();
        let time = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |elapsed| elapsed.as_nanos());
        let path = dir.join(format!("lomo-{provider}-get-{pid}-{time}-{seq}.part"));
        let mut options = File::options();
        options.write(true).create_new(true);
        #[cfg(unix)]
        std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
        let file = options.open(&path)?;
        Ok((Self(path), file))
    }
}

impl AsRef<Path> for DownloadPath {
    fn as_ref(&self) -> &Path {
        &self.0
    }
}

impl Drop for DownloadPath {
    fn drop(&mut self) {
        // A cleanup failure cannot replace the original transport error during unwinding.
        let _removed = fs::remove_file(&self.0);
    }
}

pub fn header_str<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    let value = headers.get(name)?;
    // Non-text headers provide no usable validator.
    let Ok(text) = value.to_str() else {
        return None;
    };
    Some(text)
}

fn too_large(provider: &str) -> LomoError {
    resource_limit(
        &format!("{provider}_object_too_large"),
        &format!("{provider} object exceeds the 32 MiB host streaming ceiling"),
    )
}

pub fn stage_download(
    mut response: Response,
    dir: &Path,
    provider: &str,
) -> Result<Download, LomoError> {
    if response
        .content_length()
        .is_some_and(|len| len > MAX_REMOTE_OBJECT_BYTES as u64)
    {
        return Err(too_large(provider));
    }
    let etag = header_str(response.headers(), "etag").map(str::to_owned);
    let (path, mut file) = DownloadPath::create(dir, provider).map_err(|error| {
        storage(
            &format!("{provider}_temp_create_failed"),
            &format!("failed to create {provider} temp file: {error}"),
        )
    })?;
    let mut sink = DownloadWriter {
        file: &mut file,
        hash: Sha256::new(),
        received: 0,
    };
    response.copy_to(&mut sink).map_err(|error| {
        if sink.received > MAX_REMOTE_OBJECT_BYTES {
            return too_large(provider);
        }
        network(
            &format!("{provider}_get_read_failed"),
            &format!("{provider} GET body read failed: {error}"),
            RetryDisposition::Transient,
        )
    })?;
    sink.file.sync_all().map_err(|error| {
        storage(
            &format!("{provider}_temp_sync_failed"),
            &format!("failed to fsync {provider} temp file: {error}"),
        )
    })?;
    let digest = ContentDigest::parse(&lomo_core::hex_encode(&sink.hash.finalize()))?;
    Ok((path, etag, digest))
}

struct DownloadWriter<'a> {
    file: &'a mut File,
    hash: Sha256,
    received: usize,
}

impl Write for DownloadWriter<'_> {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.received = self.received.saturating_add(buf.len());
        if self.received > MAX_REMOTE_OBJECT_BYTES {
            return Err(std::io::Error::other("object exceeds streaming ceiling"));
        }
        self.file.write_all(buf)?;
        self.hash.update(buf);
        Ok(buf.len())
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.file.flush()
    }
}

pub fn resolve_body(
    download: Option<Download>,
    provider: &str,
) -> Result<Option<RemoteResolvedObject>, LomoError> {
    let Some((path, _, digest)) = download else {
        return Ok(None);
    };
    let body = lomo_core::read_bounded(path.as_ref(), MAX_REMOTE_OBJECT_BYTES as u64).map_err(
        |error| match error {
            lomo_core::BoundedReadError::ExceedsLimit { .. } => too_large(provider),
            lomo_core::BoundedReadError::Io(error) => storage(
                &format!("{provider}_object_read_failed"),
                &format!("failed to read {provider} object body: {error}"),
            ),
        },
    )?;
    Ok(Some(RemoteResolvedObject { digest, body }))
}

pub fn conflict_body(
    object: Option<RemoteResolvedObject>,
    expected: &ContentDigest,
    provider: &str,
) -> Result<Option<Vec<u8>>, LomoError> {
    let Some(object) = object else {
        return Ok(None);
    };
    if object.digest != *expected {
        return Err(validation(
            &format!("{provider}_object_digest_mismatch"),
            &format!("{provider} object digest does not match the conflict candidate digest"),
        ));
    }
    Ok(Some(object.body))
}

pub fn publish_paths(
    batch: &PreparedRemoteBatch,
    mut put: impl FnMut(&SyncPath, &ContentDigest, Option<&str>) -> PathPublishStatus,
    delete: impl Fn(&SyncPath, &str) -> PathPublishStatus,
) -> PublishReceipt {
    let path_results = batch
        .intents
        .iter()
        .map(|intent| {
            let (path, status) = match intent {
                ProviderNeutralIntent::EnsurePresent {
                    path,
                    digest,
                    expected_remote_token,
                } => (path, put(path, digest, expected_remote_token.as_deref())),
                ProviderNeutralIntent::EnsureAbsent {
                    path,
                    expected_remote_token,
                } => (path, delete(path, expected_remote_token)),
                ProviderNeutralIntent::PullPresent { path, .. }
                | ProviderNeutralIntent::OpenConflict { path, .. }
                | ProviderNeutralIntent::ReportUnrecognized { path }
                | ProviderNeutralIntent::Hold { path, .. } => (path, PathPublishStatus::Skipped),
            };
            (path.clone(), status)
        })
        .collect();
    PublishReceipt { path_results }
}

/// A missing object and a present object without a validator are distinct observations.
pub fn verify_objects(
    expectations: &[VerifyExpectation],
    observe: impl Fn(&SyncPath) -> Result<Option<RemoteValidator>, LomoError>,
    fetch: impl Fn(&SyncPath) -> Result<Option<Download>, LomoError>,
) -> VerifiedRemoteState {
    let results = expectations
        .iter()
        .map(|expected| {
            let path = &expected.path;
            let fail = |code: &str| VerifyStatus::Failed {
                path: path.clone(),
                code: code.to_owned(),
            };
            let validator = match observe(path) {
                Err(error) => return fail(error.code()),
                Ok(None) if expected.expected_digest.is_none() => {
                    return VerifyStatus::AbsentVerified { path: path.clone() };
                }
                Ok(None) => return fail("verify_expected_present_missing"),
                Ok(Some(validator)) => validator,
            };
            let Some(digest) = &expected.expected_digest else {
                return fail("verify_expected_absent_present");
            };
            if let Some(token) = validator.strong_token()
                && Some(token) == expected.expected_token.as_deref()
            {
                return VerifyStatus::Verified {
                    path: path.clone(),
                    digest: digest.clone(),
                    remote_token: token.to_owned(),
                };
            }
            // The body was hashed while streaming. Verification needs no second file read.
            match fetch(path) {
                Ok(Some((_file, token, actual))) if actual == *digest => VerifyStatus::Verified {
                    path: path.clone(),
                    digest: actual,
                    remote_token: token.unwrap_or_else(String::new),
                },
                Ok(Some(_)) => fail("verify_digest_mismatch"),
                Ok(None) => fail("verify_expected_present_missing"),
                Err(error) => fail(error.code()),
            }
        })
        .collect();
    VerifiedRemoteState { results }
}

/// Supplies object bytes for `EnsurePresent` publishes.
pub trait PublishObjectSource {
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

impl PublishObjectSource for WorkspaceFileObjectSource {
    fn load_bytes(
        &self,
        path: &SyncPath,
        expected_digest: &ContentDigest,
    ) -> Result<Vec<u8>, LomoError> {
        let absolute = self.workspace_root.join(path.as_str());
        let bytes = lomo_core::read_bounded(&absolute, MAX_REMOTE_OBJECT_BYTES as u64).map_err(
            |error| match error {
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
            },
        )?;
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
