use std::{fs::File, path::Path, sync::Arc, time::UNIX_EPOCH};

#[cfg(unix)]
use std::os::unix::fs::MetadataExt;
#[cfg(windows)]
use std::os::windows::fs::MetadataExt;

use lomo_core::LomoError;
use lomo_media::{ImagePreview, ImagePreviewTier};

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
    ) -> Result<ImagePreview, LomoError> {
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
    ) -> Result<ImagePreview, LomoError> {
        let (size, source_key_version) = image_source_cache_key(&source)?;
        let now = i64::try_from(lomo_media::wall_clock_ms())
            .map_err(|error| storage("image_preview_clock", error.to_string()))?;
        if let Some(metadata) = self.with_reader(|reader| {
            reader.lookup_media_index(source_key, size, &source_key_version)
        })? && let Some(bytes) =
            self.thumbnail_cache()?
                .read(&metadata.content_blake3, tier, now)?
        {
            verify_image_source_cache_key(&source, size, &source_key_version)?;
            return Ok(ImagePreview { metadata, bytes });
        }

        let derived = lomo_media::derive_image_tier(&mut source, tier)?;
        verify_image_source_cache_key(&source, size, &source_key_version)?;
        if derived.metadata.size_bytes != size {
            return Err(storage(
                "image_preview_source_changed",
                "source changed while previewing",
            ));
        }
        self.thumbnail_cache()?.put_tier(
            &derived.metadata.content_blake3,
            tier,
            &derived.bytes,
            now,
        )?;
        self.store.write(|store| {
            store.upsert_media_index(source_key, &source_key_version, &derived.metadata)
        })?;
        Ok(derived)
    }

    // Only the fallible first open needs this lease. The store serializes ledger changes,
    // while content-addressed reads and private staging can run on independent workers.
    fn thumbnail_cache(&self) -> Result<Arc<lomo_store::ThumbnailCache>, LomoError> {
        let mut guard = self
            .thumbnail_cache
            .lock()
            .map_err(|error| storage("thumbnail_cache_lock_poisoned", error.to_string()))?;
        if let Some(cache) = guard.as_ref() {
            return Ok(Arc::clone(cache));
        }
        let db_path = lomo_store::database_path(&self.config.cache_dir);
        let cache = Arc::new(lomo_store::ThumbnailCache::open(&db_path)?);
        *guard = Some(Arc::clone(&cache));
        drop(guard);
        Ok(cache)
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
