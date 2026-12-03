//! Disk-backed image derivatives with durable allocation accounting.

use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    time::Duration,
};

use lomo_core::LomoError;
use lomo_media::ImageDerivatives;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};

use crate::{
    error::{corruption, from_sqlite, storage, validation},
    media_index::ImagePreviewTier,
};

const DEFAULT_QUOTA: i64 = 2 * 1024 * 1024 * 1024;
const MAX_TIER_BYTES: i64 = 16 * 1024 * 1024;
const ACCESS_BUCKET_MS: i64 = 60_000;
const CATALOG_NAME: &str = "index.db";

const CATALOG_DDL: &str = r"
CREATE TABLE thumbnail (
    digest TEXT PRIMARY KEY,
    grid_bytes INTEGER NOT NULL CHECK(grid_bytes > 0),
    preview_bytes INTEGER NOT NULL CHECK(preview_bytes > 0),
    touched INTEGER NOT NULL,
    ready INTEGER NOT NULL CHECK(ready IN (0, 1))
) STRICT, WITHOUT ROWID;
CREATE INDEX thumbnail_touched ON thumbnail(ready, touched, digest);
CREATE TABLE thumbnail_usage (
    id INTEGER PRIMARY KEY CHECK(id = 1),
    bytes INTEGER NOT NULL CHECK(bytes >= 0)
) STRICT;
INSERT INTO thumbnail_usage VALUES(1, 0);
CREATE TRIGGER thumbnail_reserve AFTER INSERT ON thumbnail BEGIN
    UPDATE thumbnail_usage SET bytes = bytes + NEW.grid_bytes + NEW.preview_bytes;
END;
CREATE TRIGGER thumbnail_release AFTER DELETE ON thumbnail BEGIN
    UPDATE thumbnail_usage SET bytes = bytes - OLD.grid_bytes - OLD.preview_bytes;
END;
PRAGMA user_version = 1;
";

pub struct ThumbnailCache {
    dir: PathBuf,
    connection: Connection,
    quota: i64,
}

impl ThumbnailCache {
    pub fn open(projection_database: &Path) -> Result<Self, LomoError> {
        let dir = projection_database.with_file_name("thumbs");
        fs::create_dir_all(&dir).map_err(cache_io)?;
        let quota = quota_bytes()?;
        let mut connection =
            Connection::open(dir.join(CATALOG_NAME)).map_err(|error| from_sqlite(&error))?;
        connection
            .busy_timeout(Duration::from_secs(5))
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "synchronous", "FULL")
            .map_err(|error| from_sqlite(&error))?;
        let tx = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let version = tx
            .pragma_query_value(None, "user_version", |row| row.get::<_, i64>(0))
            .map_err(|error| from_sqlite(&error))?;
        match version {
            0 => {
                // A cleared/lost ledger has no claims on an earlier cache's contents.
                remove_directory(&dir.join("320"))?;
                remove_directory(&dir.join("1024"))?;
                tx.execute_batch(CATALOG_DDL)
                    .map_err(|error| from_sqlite(&error))?;
            }
            1 => {}
            version => {
                return Err(validation(
                    "thumbnail_cache_schema",
                    &format!("unsupported thumbnail ledger schema {version}"),
                ));
            }
        }
        make_space(&tx, &dir, quota, 0)?;
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(Self {
            dir,
            connection,
            quota,
        })
    }

    pub fn catalog_exists(&self) -> Result<bool, LomoError> {
        self.dir.join(CATALOG_NAME).try_exists().map_err(cache_io)
    }

    pub fn read(
        &self,
        digest: &str,
        tier: ImagePreviewTier,
        now_ms: i64,
    ) -> Result<Option<Vec<u8>>, LomoError> {
        let paths = PreviewPaths::new(&self.dir, digest)?;
        let claim = thumbnail_claim(&self.connection, digest)?;
        let Some(claim) = claim.filter(|claim| claim.ready) else {
            return Ok(None);
        };
        let (path, length) = match tier {
            ImagePreviewTier::Grid => (paths.grid, claim.grid_bytes),
            ImagePreviewTier::Preview => (paths.preview, claim.preview_bytes),
        };
        let result = read_exact_tier(&path, length)?;
        let touched = now_ms.div_euclid(ACCESS_BUCKET_MS);
        if result.is_some() && claim.touched < touched {
            touch(&self.connection, digest, touched)?;
        }
        Ok(result)
    }

    pub fn put(&mut self, derived: &ImageDerivatives, now_ms: i64) -> Result<(), LomoError> {
        let digest = &derived.metadata.content_blake3;
        let paths = PreviewPaths::new(&self.dir, digest)?;
        let grid_bytes = tier_length(derived.grid_webp.len())?;
        let preview_bytes = tier_length(derived.preview_webp.len())?;
        let bytes = grid_bytes + preview_bytes;
        let touched = now_ms.div_euclid(ACCESS_BUCKET_MS);

        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        if thumbnail_claim(&tx, digest)?.is_some_and(|claim| {
            claim.ready && claim.grid_bytes == grid_bytes && claim.preview_bytes == preview_bytes
        }) && paths.has_pair(grid_bytes, preview_bytes)?
        {
            touch(&tx, digest, touched)?;
            return tx.commit().map_err(|error| from_sqlite(&error));
        }
        // Deletion precedes release. A crash can leave a claim without files, which reads as
        // a miss. Files may only be created after a durable reservation exists.
        discard_thumbnail(&tx, &paths, digest)?;
        let admitted = bytes <= self.quota;
        make_space(&tx, &self.dir, self.quota, if admitted { bytes } else { 0 })?;
        if !admitted {
            return tx.commit().map_err(|error| from_sqlite(&error));
        }
        tx.execute(
            "INSERT INTO thumbnail VALUES (?1, ?2, ?3, ?4, 0)",
            params![digest, grid_bytes, preview_bytes, touched],
        )
        .map_err(|error| from_sqlite(&error))?;
        tx.commit().map_err(|error| from_sqlite(&error))?;

        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        // A concurrent eviction or refresh can win between our reservation and the write lock.
        let Some(claim) = thumbnail_claim(&tx, digest)? else {
            return Ok(());
        };
        if claim.ready || (claim.grid_bytes, claim.preview_bytes) != (grid_bytes, preview_bytes) {
            return Ok(());
        }
        write_tier(&paths.grid, &derived.grid_webp)?;
        write_tier(&paths.preview, &derived.preview_webp)?;
        tx.execute("UPDATE thumbnail SET ready = 1 WHERE digest = ?1", [digest])
            .map_err(|error| from_sqlite(&error))?;
        tx.commit().map_err(|error| from_sqlite(&error))
    }
}

struct Claim {
    grid_bytes: i64,
    preview_bytes: i64,
    touched: i64,
    ready: bool,
}

fn thumbnail_claim(connection: &Connection, digest: &str) -> Result<Option<Claim>, LomoError> {
    connection
        .query_row(
            "SELECT grid_bytes, preview_bytes, touched, ready FROM thumbnail WHERE digest = ?1",
            [digest],
            |row| {
                Ok(Claim {
                    grid_bytes: row.get(0)?,
                    preview_bytes: row.get(1)?,
                    touched: row.get(2)?,
                    ready: row.get(3)?,
                })
            },
        )
        .optional()
        .map_err(|error| from_sqlite(&error))
}

fn touch(connection: &Connection, digest: &str, touched: i64) -> Result<(), LomoError> {
    connection
        .execute(
            "UPDATE thumbnail SET touched = ?2 WHERE digest = ?1 AND touched < ?2",
            params![digest, touched],
        )
        .map(|_| ())
        .map_err(|error| from_sqlite(&error))
}

fn make_space(
    connection: &Connection,
    dir: &Path,
    quota: i64,
    reserved_bytes: i64,
) -> Result<(), LomoError> {
    loop {
        let used: i64 = connection
            .query_row(
                "SELECT bytes FROM thumbnail_usage WHERE id = 1",
                [],
                |row| row.get(0),
            )
            .map_err(|error| from_sqlite(&error))?;
        if used <= quota - reserved_bytes {
            return Ok(());
        }
        let victim: Option<String> = connection
            .query_row(
                "SELECT digest FROM thumbnail ORDER BY ready, touched, digest LIMIT 1",
                [],
                |row| row.get(0),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        let victim = victim.ok_or_else(|| {
            corruption("thumbnail_cache_usage", "quota has no evictable derivative")
        })?;
        discard_thumbnail(connection, &PreviewPaths::new(dir, &victim)?, &victim)?;
    }
}

fn discard_thumbnail(
    connection: &Connection,
    paths: &PreviewPaths,
    digest: &str,
) -> Result<(), LomoError> {
    for path in [&paths.grid, &paths.preview] {
        remove_file(path)?;
        remove_file(&temp_path(path))?;
        #[cfg(unix)]
        sync_parent(path)?;
    }
    connection
        .execute("DELETE FROM thumbnail WHERE digest = ?1", [digest])
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

struct PreviewPaths {
    grid: PathBuf,
    preview: PathBuf,
}

impl PreviewPaths {
    fn new(dir: &Path, digest: &str) -> Result<Self, LomoError> {
        let parsed = blake3::Hash::from_hex(digest)
            .map_err(|error| validation("thumbnail_cache_digest", &error.to_string()))?;
        let hex = parsed.to_hex();
        if hex.as_str() != digest {
            return Err(validation(
                "thumbnail_cache_digest",
                "thumbnail hashes must use lowercase hexadecimal",
            ));
        }
        let prefix = hex
            .as_str()
            .get(..2)
            .ok_or_else(|| corruption("thumbnail_cache_digest", "empty hash prefix"))?;
        let filename = format!("{hex}.webp");
        Ok(Self {
            grid: dir.join("320").join(prefix).join(&filename),
            preview: dir.join("1024").join(prefix).join(filename),
        })
    }

    fn has_pair(&self, grid_bytes: i64, preview_bytes: i64) -> Result<bool, LomoError> {
        Ok(regular_length(&self.grid)? == Some(byte_limit(grid_bytes)?)
            && regular_length(&self.preview)? == Some(byte_limit(preview_bytes)?))
    }
}

fn read_exact_tier(path: &Path, length: i64) -> Result<Option<Vec<u8>>, LomoError> {
    let length = byte_limit(length)?;
    if regular_length(path)? != Some(length) {
        return Ok(None);
    }
    let file = match File::open(path) {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(cache_io(error)),
    };
    let mut bytes = Vec::new();
    file.take(length + 1)
        .read_to_end(&mut bytes)
        .map_err(cache_io)?;
    Ok((bytes.len() as u64 == length).then_some(bytes))
}

fn write_tier(path: &Path, bytes: &[u8]) -> Result<(), LomoError> {
    let parent = path
        .parent()
        .ok_or_else(|| corruption("thumbnail_cache_path", "missing tier directory"))?;
    fs::create_dir_all(parent).map_err(cache_io)?;
    let temp = temp_path(path);
    remove_file(path)?;
    remove_file(&temp)?;
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&temp)
        .map_err(cache_io)?;
    file.write_all(bytes).map_err(cache_io)?;
    drop(file);
    fs::rename(temp, path).map_err(cache_io)
}

fn temp_path(path: &Path) -> PathBuf {
    path.with_extension("part")
}

fn regular_length(path: &Path) -> Result<Option<u64>, LomoError> {
    match fs::symlink_metadata(path) {
        Ok(info) if info.is_file() => Ok(Some(info.len())),
        Ok(_) => Err(corruption(
            "thumbnail_cache_path",
            "thumbnail is not a regular file",
        )),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(cache_io(error)),
    }
}

fn remove_file(path: &Path) -> Result<(), LomoError> {
    remove_if_present(fs::remove_file(path))
}

fn remove_directory(path: &Path) -> Result<(), LomoError> {
    remove_if_present(fs::remove_dir_all(path))
}

fn remove_if_present(result: io::Result<()>) -> Result<(), LomoError> {
    match result {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(cache_io(error)),
    }
}

#[cfg(unix)]
fn sync_parent(path: &Path) -> Result<(), LomoError> {
    let parent = path
        .parent()
        .ok_or_else(|| corruption("thumbnail_cache_path", "missing thumbnail parent"))?;
    match File::open(parent) {
        Ok(directory) => directory.sync_all().map_err(cache_io),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(cache_io(error)),
    }
}

fn tier_length(length: usize) -> Result<i64, LomoError> {
    let length = i64::try_from(length)
        .map_err(|error| validation("thumbnail_cache_size", &error.to_string()))?;
    byte_limit(length)?;
    Ok(length)
}

fn byte_limit(length: i64) -> Result<u64, LomoError> {
    if !(1..=MAX_TIER_BYTES).contains(&length) {
        return Err(validation(
            "thumbnail_cache_size",
            "encoded thumbnail size is unsupported",
        ));
    }
    u64::try_from(length).map_err(|error| validation("thumbnail_cache_size", &error.to_string()))
}

fn quota_bytes() -> Result<i64, LomoError> {
    match std::env::var("LOMO_THUMBNAIL_CACHE_BYTES") {
        Ok(raw) => match raw.parse::<i64>() {
            Ok(bytes) if bytes >= 0 => Ok(bytes),
            _ => Err(validation(
                "thumbnail_cache_quota",
                "LOMO_THUMBNAIL_CACHE_BYTES must be a nonnegative integer",
            )),
        },
        Err(std::env::VarError::NotPresent) => Ok(DEFAULT_QUOTA),
        Err(error) => Err(validation("thumbnail_cache_quota", &error.to_string())),
    }
}

fn cache_io(error: impl std::fmt::Display) -> LomoError {
    storage("thumbnail_cache_io", &error.to_string())
}
