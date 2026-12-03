//! Publishes explicitly resolved binary candidates through the workspace capability.

use lomo_core::{DocumentKind, LomoError, RelativeWorkspacePath, Sha256Digest};
use lomo_workspace::{IMAGES_ROOT_NAME, MEDIA_ROOT_NAME, VOICE_ROOT_NAME};
use sha2::{Digest, Sha256};

use crate::{
    WorkspaceSession,
    error::{conflict, validation},
};

impl WorkspaceSession {
    /// Publishes the remote candidate if the original local digest still agrees with the plan.
    ///
    /// # Errors
    /// Invalid attachment paths, missing evidence, concurrent edits, or publication failures.
    pub fn publish_sync_attachment(
        &self,
        path: &RelativeWorkspacePath,
        local_digest: Option<&str>,
        remote_digest: &str,
        contents: &[u8],
    ) -> Result<(), LomoError> {
        if !matches!(
            path.as_str().split_once('/'),
            Some((IMAGES_ROOT_NAME | MEDIA_ROOT_NAME | VOICE_ROOT_NAME, _))
        ) || path
            .as_str()
            .split('/')
            .any(|segment| segment.starts_with('.'))
        {
            return Err(validation(
                "sync_attachment_path_invalid",
                "expected a user attachment path",
            ));
        }
        let desired = Sha256Digest::parse(remote_digest)?;
        if desired.as_str() != lomo_core::hex_encode(&Sha256::digest(contents)) {
            return Err(validation(
                "sync_attachment_digest_mismatch",
                "candidate bytes disagree with their declared digest",
            ));
        }
        let expected = local_digest.map(Sha256Digest::parse).transpose()?;
        let held = self.write_behind.exclusive()?;
        self.require_verified_projection()?;
        self.recover_pending(&held)?;
        let io = self.io();
        let current = io.stat(path)?;
        let observed = match &current {
            None => None,
            Some(stat) if stat.kind() == DocumentKind::File => {
                Some(stat.evidence().verified_digest().ok_or_else(|| {
                    validation(
                        "sync_attachment_digest_missing",
                        "attachment stat did not provide a verified digest",
                    )
                })?)
            }
            Some(_) => {
                return Err(conflict(
                    "sync_attachment_target_changed",
                    "attachment path now names a directory",
                ));
            }
        };
        if observed == Some(&desired) {
            return Ok(());
        }
        if observed != expected.as_ref() {
            return Err(conflict(
                "sync_attachment_target_changed",
                "local attachment no longer matches the synchronization plan",
            ));
        }
        io.write_against(
            path,
            current.as_ref().map(lomo_core::DocumentMetadata::evidence),
            contents,
        )?;
        Ok(())
    }
}
