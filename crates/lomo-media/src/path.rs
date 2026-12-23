//! Canonical media relative-path validation via workspace path policy.

use std::path::Path;

use lomo_core::LomoError;
use lomo_workspace::{LOMO_DIR_NAME, LOMO_SQLITE_ROOT_NAME, WorkspaceRelativePath};
use serde::{Deserialize, Serialize};

use crate::error::validation;
use crate::identity::MediaMime;
use crate::orphan::MEDIA_TRASH_DIR_NAME;
use crate::stage::STAGE_DIR_NAME;

/// Media relative path: thin newtype over [`WorkspaceRelativePath`].
#[derive(Clone, Debug, Eq, Hash, PartialEq, Serialize, Deserialize)]
pub struct MediaRelativePath(WorkspaceRelativePath);

impl MediaRelativePath {
    /// Parses a canonical workspace-relative media path without normalization.
    ///
    /// # Errors
    ///
    /// Returns validation for empty/absolute/ambiguous/escaped/oversized paths.
    pub fn parse(raw: &str) -> Result<Self, LomoError> {
        let inner = WorkspaceRelativePath::parse(raw)?;
        // Media paths must not land under control dirs that are never media.
        let first = raw.split('/').next().unwrap_or("");
        if matches!(
            first,
            LOMO_DIR_NAME | LOMO_SQLITE_ROOT_NAME | MEDIA_TRASH_DIR_NAME | STAGE_DIR_NAME
        ) {
            // Staging/trash roots are owned paths; only forbid .lomo and sqlite as media targets.
            if matches!(first, LOMO_DIR_NAME | LOMO_SQLITE_ROOT_NAME) {
                return Err(validation(
                    "invalid_media_path_root",
                    "media path must not target .lomo or .lomo-sqlite control directories",
                ));
            }
        }
        Ok(Self(inner))
    }

    #[must_use]
    pub fn as_str(&self) -> &str {
        self.0.as_str()
    }

    #[must_use]
    pub const fn workspace_path(&self) -> &WorkspaceRelativePath {
        &self.0
    }
}

/// Suggests a human final relative path under `media/` using mime extension (not hash name).
///
/// # Errors
///
/// Returns validation when the composed path is invalid.
pub fn suggest_human_relative_path(
    human_stem: &str,
    mime: MediaMime,
) -> Result<MediaRelativePath, LomoError> {
    let stem = if human_stem.trim().is_empty() {
        "attachment"
    } else {
        human_stem.trim()
    };
    // Strip path separators from stem for safety.
    let safe: String = stem
        .chars()
        .map(|c| {
            if c == '/' || c == '\\' || c.is_control() {
                '_'
            } else {
                c
            }
        })
        .collect();
    let relative = format!("media/{safe}.{}", mime.preferred_extension());
    MediaRelativePath::parse(&relative)
}

/// Names a committed attachment using a content hash and the owner's calendar partition.
///
/// # Errors
/// Rejects invalid date or filename components and failed streaming reads.
pub fn sharded_media_path(
    source: &Path,
    relative_name: &str,
    year: i32,
) -> Result<MediaRelativePath, LomoError> {
    if !(1..=9999).contains(&year) {
        return Err(validation(
            "invalid_media_partition",
            "expected a valid year",
        ));
    }
    let name = Path::new(relative_name);
    let extension = name
        .extension()
        .and_then(|extension| extension.to_str())
        .map(str::to_ascii_lowercase)
        .ok_or_else(|| validation("invalid_media_filename", "missing media extension"))?;
    crate::classify_extension(&extension)
        .ok_or_else(|| validation("invalid_media_filename", "unsupported media extension"))?;
    let namespace = lomo_workspace::MEDIA_ROOT_NAME;
    let stem = name
        .file_stem()
        .and_then(|stem| stem.to_str())
        .ok_or_else(|| validation("invalid_media_filename", "missing media filename stem"))?;
    let safe: String = stem
        .chars()
        .take(45)
        .map(|character| {
            if character.is_alphanumeric() || matches!(character, '-' | '_' | '.') {
                character
            } else {
                '_'
            }
        })
        .collect();
    let mut file = std::fs::File::open(source)
        .map_err(|error| crate::error::storage("media_hash_open_failed", &error.to_string()))?;
    let mut hasher = blake3::Hasher::new();
    hasher
        .update_reader(&mut file)
        .map_err(|error| crate::error::storage("media_hash_read_failed", &error.to_string()))?;
    let digest = hasher.finalize().to_hex();
    let short = digest.as_str().get(..8).ok_or_else(|| {
        validation(
            "invalid_media_hash",
            "media digest is shorter than eight characters",
        )
    })?;
    MediaRelativePath::parse(&format!("{year:04}/{namespace}/{safe}_{short}.{extension}"))
}
