use std::{fs::File, path::Path, time::UNIX_EPOCH};

#[cfg(unix)]
use std::os::unix::fs::MetadataExt;
#[cfg(windows)]
use std::os::windows::fs::MetadataExt;

use lomo_core::LomoError;
use lomo_store::{CachedImagePreview, ImagePreviewTier};

use crate::{WorkspaceSession, error::storage};

impl WorkspaceSession {
    /// Resolves a private derivative from a host-opened local original.
    ///
    /// # Errors
    /// Surfaces input, concurrent source modification and projection failures.
    pub fn image_preview(
        &self,
        source_key: &str,
        source_path: &Path,
        tier: ImagePreviewTier,
    ) -> Result<CachedImagePreview, LomoError> {
        let source = File::open(source_path)
            .map_err(|error| storage("image_preview_open", error.to_string()))?;
        self.image_preview_from_file(source_key, source, tier)
    }

    /// Decodes the original from a platform-granted file handle.
    ///
    /// # Errors
    /// Surfaces input, concurrent source modification and projection failures.
    pub fn image_preview_from_file(
        &self,
        source_key: &str,
        mut source: File,
        tier: ImagePreviewTier,
    ) -> Result<CachedImagePreview, LomoError> {
        let (size, source_key_version) = image_source_cache_key(&source)?;
        let now = i64::try_from(lomo_media::wall_clock_ms())
            .map_err(|error| storage("image_preview_clock", error.to_string()))?;
        if let Some(hit) = self.with_store_mut(|store| {
            store.cached_image_preview(source_key, size, &source_key_version, tier, now)
        })? {
            verify_image_source_cache_key(&source, size, &source_key_version)?;
            return Ok(hit);
        }

        let _decode_guard = self
            .image_preview_lock
            .lock()
            .map_err(|error| storage("image_preview_lock", error.to_string()))?;
        if let Some(hit) = self.with_store_mut(|store| {
            store.cached_image_preview(source_key, size, &source_key_version, tier, now)
        })? {
            verify_image_source_cache_key(&source, size, &source_key_version)?;
            return Ok(hit);
        }

        let derived = lomo_media::derive_image(&mut source)?;
        verify_image_source_cache_key(&source, size, &source_key_version)?;
        if derived.metadata.size_bytes != size {
            return Err(storage(
                "image_preview_source_changed",
                "source changed while previewing",
            ));
        }
        self.with_store_mut(|store| {
            store.cache_image_preview(source_key, &source_key_version, &derived, now)
        })?;
        Ok(CachedImagePreview {
            metadata: derived.metadata,
            webp: match tier {
                ImagePreviewTier::Grid => derived.grid_webp,
                ImagePreviewTier::Preview => derived.preview_webp,
            },
        })
    }
}

fn verify_image_source_cache_key(
    file: &File,
    size: u64,
    source_key_version: &str,
) -> Result<(), LomoError> {
    let (observed_size, observed_key) = image_source_cache_key(file)?;
    if observed_size != size || observed_key != source_key_version {
        return Err(storage(
            "image_preview_source_changed",
            "source changed while previewing",
        ));
    }
    Ok(())
}

fn image_source_cache_key(file: &File) -> Result<(u64, String), LomoError> {
    let metadata = file
        .metadata()
        .map_err(|error| storage("image_preview_stat", error.to_string()))?;
    if !metadata.is_file() {
        return Err(storage(
            "image_preview_not_seekable",
            "image preview requires a regular file",
        ));
    }
    let modified = metadata
        .modified()
        .map_err(|error| storage("image_preview_stat", error.to_string()))?;
    let nanos = match modified.duration_since(UNIX_EPOCH) {
        Ok(elapsed) => i64::try_from(elapsed.as_nanos()),
        Err(earlier) => i64::try_from(earlier.duration().as_nanos()).map(|nanos| -nanos),
    }
    .map_err(|error| storage("image_preview_stat", error.to_string()))?;
    #[cfg(unix)]
    let key = format!(
        "{nanos}:{}:{}:{}:{}",
        metadata.dev(),
        metadata.ino(),
        metadata.ctime(),
        metadata.ctime_nsec(),
    );
    #[cfg(windows)]
    let key = format!("{nanos}:{}", metadata.creation_time());
    #[cfg(not(any(unix, windows)))]
    let key = nanos.to_string();
    Ok((metadata.len(), key))
}
