use lomo_core::LomoError;
use lomo_media::{ImageDerivatives, ImageMetadata};
use rusqlite::{OptionalExtension, params};

use crate::{
    Store,
    error::{from_sqlite, storage, validation},
    thumbnail_cache::ThumbnailCache,
};

pub const MEDIA_INDEX_DDL: &str = r"
CREATE TABLE IF NOT EXISTS media_index (
    source_key TEXT PRIMARY KEY NOT NULL,
    size_bytes INTEGER NOT NULL,
    source_stamp TEXT NOT NULL,
    content_blake3 TEXT NOT NULL,
    width INTEGER NOT NULL,
    height INTEGER NOT NULL,
    orientation INTEGER NOT NULL,
    thumbhash BLOB NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_media_index_content ON media_index(content_blake3);
CREATE TABLE IF NOT EXISTS media_location (
    scan TEXT NOT NULL,
    relative_path TEXT NOT NULL,
    basename TEXT NOT NULL,
    location TEXT NOT NULL,
    PRIMARY KEY (scan, relative_path)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_media_location_basename
    ON media_location(scan, basename, relative_path);
CREATE TABLE IF NOT EXISTS media_location_scan (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    active_scan TEXT NOT NULL
);
";

/// Provider-observed location of an image under its logical workspace path.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MediaLocation {
    pub relative_path: String,
    pub location: String,
}

pub fn begin_location_scan(conn: &rusqlite::Connection) -> Result<(), LomoError> {
    conn.execute(
        "DELETE FROM media_location
         WHERE scan IS NOT (SELECT active_scan FROM media_location_scan WHERE id = 1)",
        [],
    )
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

pub fn insert_location_page(
    conn: &mut rusqlite::Connection,
    scan: &str,
    rows: &[MediaLocation],
) -> Result<(), LomoError> {
    if scan.is_empty() || rows.len() > 512 {
        return Err(validation(
            "media_location_page_invalid",
            "expected a scan id and at most 512 locations",
        ));
    }
    let tx = conn.transaction().map_err(|error| from_sqlite(&error))?;
    {
        let mut insert = tx
            .prepare(
                "INSERT INTO media_location (scan, relative_path, basename, location)
             VALUES (?1, ?2, ?3, ?4)",
            )
            .map_err(|error| from_sqlite(&error))?;
        for row in rows {
            let relative = lomo_workspace::WorkspaceRelativePath::parse(&row.relative_path)?;
            if relative.as_str() != row.relative_path || row.location.is_empty() {
                return Err(validation(
                    "media_location_invalid",
                    "expected a canonical path and location",
                ));
            }
            let basename = row.relative_path.rsplit('/').next().ok_or_else(|| {
                validation("media_location_invalid", "expected a nonempty filename")
            })?;
            insert
                .execute(params![scan, row.relative_path, basename, row.location])
                .map_err(|error| from_sqlite(&error))?;
        }
    }
    tx.commit().map_err(|error| from_sqlite(&error))
}

pub fn publish_location_scan(
    conn: &mut rusqlite::Connection,
    scan: &str,
    count: u64,
) -> Result<(), LomoError> {
    if scan.is_empty() {
        return Err(validation(
            "media_location_scan_invalid",
            "expected a scan id",
        ));
    }
    let tx = conn.transaction().map_err(|error| from_sqlite(&error))?;
    let staged: i64 = tx
        .query_row(
            "SELECT count(*) FROM media_location WHERE scan = ?1",
            [scan],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    if staged != sqlite_size(count)? {
        return Err(validation(
            "media_location_scan_incomplete",
            "image inventory changed while scanning",
        ));
    }
    tx.execute(
        "INSERT INTO media_location_scan VALUES (1, ?1)
         ON CONFLICT(id) DO UPDATE SET active_scan = excluded.active_scan",
        [scan],
    )
    .map_err(|error| from_sqlite(&error))?;
    tx.execute("DELETE FROM media_location WHERE scan <> ?1", [scan])
        .map_err(|error| from_sqlite(&error))?;
    tx.commit().map_err(|error| from_sqlite(&error))
}

pub const MAX_MEDIA_LOOKUPS: usize = 512;

pub fn lookup_locations(
    conn: &rusqlite::Connection,
    scan: &str,
    paths: &[(&str, bool)],
) -> Result<Vec<(u32, MediaLocation)>, LomoError> {
    if paths.len() > MAX_MEDIA_LOOKUPS {
        return Err(validation(
            "media_lookup_page_invalid",
            "too many image lookups in one page",
        ));
    }
    let mut admitted = Vec::with_capacity(paths.len());
    for (index, (path, basename)) in paths.iter().enumerate() {
        // A malformed authored destination has no candidate. Its neighbours still resolve.
        if let Ok(normalized) = lomo_workspace::WorkspaceRelativePath::parse(path)
            && normalized.as_str() == *path
            && (!basename || !path.contains('/'))
        {
            admitted.push((path, basename, index));
        }
    }
    let paths = serde_json::to_string(&admitted)
        .map_err(|error| validation("media_lookup_page_invalid", &error.to_string()))?;
    let mut statement = conn
        .prepare(
            "SELECT json_extract(requested.value,'$[2]'),
            CASE json_extract(requested.value,'$[1]')
            WHEN 1 THEN (
                SELECT json_group_array(json_array(relative_path, location))
                FROM (
                    SELECT relative_path, location
                    FROM media_location INDEXED BY idx_media_location_basename
                    WHERE scan=?1 AND basename=json_extract(requested.value,'$[0]')
                    ORDER BY relative_path LIMIT 2
                )
            )
            ELSE (
                SELECT json_array(json_array(relative_path,location)) FROM media_location
                WHERE scan=?1 AND relative_path=json_extract(requested.value,'$[0]')
            )
            END
         FROM json_each(?2) AS requested
         WHERE ?1=(SELECT active_scan FROM media_location_scan WHERE id=1)
         ORDER BY requested.key",
        )
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map(params![scan, paths], |row| {
            Ok((row.get::<_, u32>(0)?, row.get::<_, Option<String>>(1)?))
        })
        .map_err(|error| from_sqlite(&error))?;
    let mut matches = Vec::new();
    for row in rows {
        let (index, claims) = row.map_err(|error| from_sqlite(&error))?;
        if let Some(claims) = claims {
            let locations: Vec<(String, String)> =
                serde_json::from_str(&claims).map_err(|error| {
                    crate::error::corruption("media_lookup_result_invalid", &error.to_string())
                })?;
            matches.extend(locations.into_iter().map(|(relative_path, location)| {
                (
                    index,
                    MediaLocation {
                        relative_path,
                        location,
                    },
                )
            }));
        }
    }
    Ok(matches)
}

/// Selects the encoded thumbnail sent across the presentation boundary.
#[derive(Clone, Copy)]
pub enum ImagePreviewTier {
    Grid,
    Preview,
}

/// A projected image record and the requested WebP tier.
pub struct CachedImagePreview {
    pub metadata: ImageMetadata,
    pub webp: Vec<u8>,
}

impl Store {
    /// Retrieves the cached derivative only when its source witness matches.
    ///
    /// # Errors
    /// Returns projection errors if SQLite cannot read or touch the entry.
    pub fn cached_image_preview(
        &mut self,
        source_key: &str,
        size: u64,
        source_stamp: &str,
        tier: ImagePreviewTier,
        now_ms: i64,
    ) -> Result<Option<CachedImagePreview>, LomoError> {
        let hit = self
            .opened
            .connection
            .query_row(
                "SELECT content_blake3, width, height, orientation, thumbhash
                 FROM media_index WHERE source_key = ?1 AND size_bytes = ?2 AND source_stamp = ?3",
                params![source_key, sqlite_size(size)?, source_stamp],
                |row| {
                    Ok(ImageMetadata {
                        content_blake3: row.get(0)?,
                        size_bytes: size,
                        width: row.get(1)?,
                        height: row.get(2)?,
                        orientation: row.get(3)?,
                        thumbhash: row.get(4)?,
                    })
                },
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        let Some(metadata) = hit else {
            return Ok(None);
        };
        let webp = self
            .thumbnail_cache()?
            .read(&metadata.content_blake3, tier, now_ms)?;
        Ok(webp.map(|webp| CachedImagePreview { metadata, webp }))
    }

    /// Publishes both generated tiers under a quota-bound claim and records observed metadata.
    ///
    /// # Errors
    /// Returns projection errors if either the cache write or quota enforcement fails.
    pub fn cache_image_preview(
        &mut self,
        source_key: &str,
        source_stamp: &str,
        derived: &ImageDerivatives,
        now_ms: i64,
    ) -> Result<(), LomoError> {
        self.thumbnail_cache()?.put(derived, now_ms)?;
        let facts = &derived.metadata;
        self.opened.connection.execute(
            "INSERT INTO media_index
             (source_key, size_bytes, source_stamp, content_blake3, width, height, orientation, thumbhash)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(source_key) DO UPDATE SET size_bytes = excluded.size_bytes,
                 source_stamp = excluded.source_stamp, content_blake3 = excluded.content_blake3,
                 width = excluded.width, height = excluded.height, orientation = excluded.orientation,
                 thumbhash = excluded.thumbhash",
            params![source_key, sqlite_size(facts.size_bytes)?, source_stamp, facts.content_blake3, facts.width,
                    facts.height, facts.orientation, facts.thumbhash],
        ).map(|_| ()).map_err(|error| from_sqlite(&error))
    }

    fn thumbnail_cache(&mut self) -> Result<&mut ThumbnailCache, LomoError> {
        let present = self
            .thumbnail_cache
            .as_ref()
            .map(ThumbnailCache::catalog_exists)
            .transpose()?;
        if present != Some(true) {
            self.thumbnail_cache = Some(ThumbnailCache::open(&self.opened.database_path)?);
        }
        self.thumbnail_cache.as_mut().ok_or_else(|| {
            storage(
                "thumbnail_cache_missing",
                "thumbnail catalogue did not open",
            )
        })
    }
}

fn sqlite_size(size: u64) -> Result<i64, LomoError> {
    i64::try_from(size).map_err(|error| validation("image_preview_size", &error.to_string()))
}
