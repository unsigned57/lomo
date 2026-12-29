//! Disk-backed image derivatives with durable allocation accounting.

use std::{
    collections::HashMap,
    fs::{self, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    sync::{Mutex, MutexGuard},
    time::Duration,
};

use lomo_core::LomoError;
use lomo_media::ImagePreviewTier;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use tempfile::NamedTempFile;

use crate::error::{corruption, from_sqlite, storage, validation};

const DEFAULT_QUOTA: i64 = 2 * 1024 * 1024 * 1024;
const MAX_TIER_BYTES: i64 = 16 * 1024 * 1024;
const ACCESS_BUCKET_MS: i64 = 60_000;
const TOUCH_FLUSH_THRESHOLD: usize = 64;
const CATALOG_NAME: &str = "index.db";
const CATALOG_VERSION: i64 = 3;
const GRID_EDGE: u16 = ImagePreviewTier::Grid.longest_edge();
const PREVIEW_EDGE: u16 = ImagePreviewTier::Preview.longest_edge();

const CATALOG_DDL: &str = r"
CREATE TABLE thumbnail (
    digest TEXT NOT NULL,
    tier INTEGER NOT NULL CHECK(tier IN (320, 1024)),
    bytes INTEGER NOT NULL CHECK(bytes > 0),
    touched INTEGER NOT NULL,
    ready INTEGER NOT NULL CHECK(ready IN (0, 1)),
    PRIMARY KEY (digest, tier)
) STRICT, WITHOUT ROWID;
CREATE INDEX thumbnail_touched ON thumbnail(ready, touched, digest, tier);
CREATE TABLE thumbnail_usage (
    id INTEGER PRIMARY KEY CHECK(id = 1),
    bytes INTEGER NOT NULL CHECK(bytes >= 0)
) STRICT;
INSERT INTO thumbnail_usage VALUES(1, 0);
CREATE TRIGGER thumbnail_reserve AFTER INSERT ON thumbnail BEGIN
    UPDATE thumbnail_usage SET bytes = bytes + NEW.bytes;
END;
CREATE TRIGGER thumbnail_release AFTER DELETE ON thumbnail BEGIN
    UPDATE thumbnail_usage SET bytes = bytes - OLD.bytes;
END;
";

pub struct ThumbnailCache {
    dir: PathBuf,
    quota: i64,
    ledger: Mutex<ThumbnailLedger>,
}

struct ThumbnailLedger {
    connection: Connection,
    // Approximate LRU hints live only until the next batch or admission. Closing a
    // session never blocks on writes for these hints. File quota is always durable.
    pending_touches: HashMap<(String, u16), i64>,
}

impl ThumbnailCache {
    /// Opens or initializes the disposable thumbnail cache ledger.
    ///
    /// # Errors
    /// Propagates filesystem, quota configuration, and SQLite errors.
    pub fn open(projection_database: &Path) -> Result<Self, LomoError> {
        let dir = projection_database.with_file_name("thumbs");
        fs::create_dir_all(&dir).map_err(cache_io)?;
        let quota = quota_bytes()?;
        let mut connection =
            Connection::open(dir.join(CATALOG_NAME)).map_err(|error| from_sqlite(&error))?;
        connection
            .busy_timeout(Duration::from_secs(5))
            .map_err(|error| from_sqlite(&error))?;
        let journal_mode: String = connection
            .pragma_update_and_check(None, "journal_mode", "WAL", |row| row.get(0))
            .map_err(|error| from_sqlite(&error))?;
        if !journal_mode.eq_ignore_ascii_case("wal") {
            return Err(validation(
                "thumbnail_cache_journal_mode",
                "thumbnail cache requires WAL mode",
            ));
        }
        connection
            .pragma_update(None, "synchronous", "NORMAL")
            .map_err(|error| from_sqlite(&error))?;
        let tx = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let version = tx
            .pragma_query_value(None, "user_version", |row| row.get::<_, i64>(0))
            .map_err(|error| from_sqlite(&error))?;
        match version {
            0 | 1 => {
                // Disposable cache: upgrade wipes legacy v1 two-tier rows and files.
                remove_directory(&dir.join("320"))?;
                remove_directory(&dir.join("1024"))?;
                tx.execute_batch(
                    "DROP INDEX IF EXISTS thumbnail_touched;
                     DROP TABLE IF EXISTS thumbnail;
                     DROP TABLE IF EXISTS thumbnail_usage;",
                )
                .map_err(|error| from_sqlite(&error))?;
                tx.execute_batch(CATALOG_DDL)
                    .map_err(|error| from_sqlite(&error))?;
            }
            2 => {
                // V2 could publish undersized JPEGs under either tier. Keep old files
                // charged against quota and evict them first until replaced on demand.
                tx.execute("UPDATE thumbnail SET ready = 0 WHERE ready = 1", [])
                    .map_err(|error| from_sqlite(&error))?;
            }
            CATALOG_VERSION => {}
            version => {
                return Err(validation(
                    "thumbnail_cache_schema",
                    &format!("unsupported thumbnail ledger schema {version}"),
                ));
            }
        }
        if version != CATALOG_VERSION {
            tx.pragma_update(None, "user_version", CATALOG_VERSION)
                .map_err(|error| from_sqlite(&error))?;
        }
        make_space(&tx, &dir, quota, 0)?;
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(Self {
            dir,
            quota,
            ledger: Mutex::new(ThumbnailLedger {
                connection,
                pending_touches: HashMap::new(),
            }),
        })
    }

    fn ledger(&self) -> Result<MutexGuard<'_, ThumbnailLedger>, LomoError> {
        self.ledger
            .lock()
            .map_err(|error| storage("thumbnail_ledger_lock_poisoned", &error.to_string()))
    }

    /// Reads a content-addressed derivative without holding the ledger over file I/O.
    /// A concurrent eviction may turn the lookup into a miss. An open file still
    /// identifies the same digest and tier even if its directory entry is replaced.
    ///
    /// # Errors
    /// Propagates validation, SQLite, and disk I/O errors.
    pub fn read(
        &self,
        digest: &str,
        tier: ImagePreviewTier,
        now_ms: i64,
    ) -> Result<Option<Vec<u8>>, LomoError> {
        let edge = tier.longest_edge();
        let path = tier_path(&self.dir, digest, edge)?;
        let claim = thumbnail_claim(&self.ledger()?.connection, digest, edge)?;
        let Some(claim) = claim else {
            return Ok(None);
        };
        if !claim.ready {
            return Ok(None);
        }
        let result = read_exact_tier(&path, claim.bytes)?;
        let touched = now_ms.div_euclid(ACCESS_BUCKET_MS);
        if result.is_some() && claim.touched < touched {
            self.ledger()?.record_touch(digest, edge, touched)?;
        }
        Ok(result)
    }

    /// Stages encoded bytes privately. Only the short ledger update, eviction and
    /// publication run under the writer transaction. Concurrent fills of an identical
    /// content digest never remove each other's temporary files.
    ///
    /// # Errors
    /// Propagates validation, SQLite, and disk I/O errors.
    pub fn put_tier(
        &self,
        digest: &str,
        tier: ImagePreviewTier,
        bytes_data: &[u8],
        now_ms: i64,
    ) -> Result<(), LomoError> {
        let edge = tier.longest_edge();
        let path = tier_path(&self.dir, digest, edge)?;
        let bytes = tier_length(bytes_data.len())?;
        let touched = now_ms.div_euclid(ACCESS_BUCKET_MS);
        let admitted = bytes <= self.quota;
        let existing = |connection: &Connection| -> Result<bool, LomoError> {
            Ok(thumbnail_claim(connection, digest, edge)?
                .is_some_and(|claim| claim.ready && claim.bytes == bytes)
                && regular_length(&path)? == Some(byte_limit(bytes)?))
        };
        if admitted {
            let mut ledger = self.ledger()?;
            if existing(&ledger.connection)? {
                return ledger.record_touch(digest, edge, touched);
            }
        }
        let staged = admitted
            .then(|| stage_tier(&path, bytes_data))
            .transpose()?;
        let mut ledger = self.ledger()?;
        let ThumbnailLedger {
            connection,
            pending_touches,
        } = &mut *ledger;
        let tx = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        flush_touch_batch(&tx, pending_touches)?;
        let mut published = false;
        if let Some(staged) = staged {
            if existing(&tx)? {
                touch(&tx, digest, edge, touched)?;
            } else {
                tx.execute(
                    "DELETE FROM thumbnail WHERE digest = ?1 AND tier = ?2",
                    params![digest, edge],
                )
                .map_err(|error| from_sqlite(&error))?;
                make_space(&tx, &self.dir, self.quota, bytes)?;
                tx.execute(
                    "INSERT INTO thumbnail VALUES (?1, ?2, ?3, ?4, 1)",
                    params![digest, edge, bytes, touched],
                )
                .map_err(|error| from_sqlite(&error))?;
                staged.persist(&path).map_err(cache_io)?;
                published = true;
            }
        } else {
            discard_tier(&tx, &path, digest, edge)?;
            make_space(&tx, &self.dir, self.quota, 0)?;
        }
        if let Err(error) = tx.commit() {
            if published {
                remove_file(&path).map_err(|cleanup| cache_io(format!(
                    "catalogue commit failed: {error}, unpublished tier cleanup failed: {cleanup}"
                )))?;
            }
            return Err(from_sqlite(&error));
        }
        pending_touches.clear();
        drop(ledger);
        Ok(())
    }
}

impl ThumbnailLedger {
    fn record_touch(&mut self, digest: &str, edge: u16, touched: i64) -> Result<(), LomoError> {
        // If SQLite is busy, surface the error and retain the batch for the next attempt.
        if self.pending_touches.len() >= TOUCH_FLUSH_THRESHOLD {
            let tx = self
                .connection
                .transaction_with_behavior(TransactionBehavior::Immediate)
                .map_err(|error| from_sqlite(&error))?;
            flush_touch_batch(&tx, &self.pending_touches)?;
            tx.commit().map_err(|error| from_sqlite(&error))?;
            self.pending_touches.clear();
        }
        let slot = self
            .pending_touches
            .entry((digest.to_owned(), edge))
            .or_insert(touched);
        *slot = (*slot).max(touched);
        Ok(())
    }
}

fn flush_touch_batch(
    tx: &Connection,
    batch: &HashMap<(String, u16), i64>,
) -> Result<(), LomoError> {
    if batch.is_empty() {
        return Ok(());
    }
    let mut statement = tx
        .prepare_cached(
            "UPDATE thumbnail SET touched = ?3 WHERE digest = ?1 AND tier = ?2 AND touched < ?3",
        )
        .map_err(|error| from_sqlite(&error))?;
    for ((digest, edge), touched) in batch {
        statement
            .execute(params![digest, edge, touched])
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

struct Claim {
    bytes: i64,
    touched: i64,
    ready: bool,
}

fn thumbnail_claim(
    connection: &Connection,
    digest: &str,
    edge: u16,
) -> Result<Option<Claim>, LomoError> {
    connection
        .prepare_cached(
            "SELECT bytes, touched, ready FROM thumbnail WHERE digest = ?1 AND tier = ?2",
        )
        .map_err(|error| from_sqlite(&error))?
        .query_row(params![digest, edge], |row| {
            Ok(Claim {
                bytes: row.get(0)?,
                touched: row.get(1)?,
                ready: row.get(2)?,
            })
        })
        .optional()
        .map_err(|error| from_sqlite(&error))
}

fn touch(connection: &Connection, digest: &str, edge: u16, touched: i64) -> Result<(), LomoError> {
    connection
        .execute(
            "UPDATE thumbnail SET touched = ?3 WHERE digest = ?1 AND tier = ?2 AND touched < ?3",
            params![digest, edge, touched],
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
        let victim: Option<(String, u16)> = connection
            .query_row(
                "SELECT digest, tier FROM thumbnail ORDER BY ready, touched, digest, tier LIMIT 1",
                [],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        let (victim, edge) = victim.ok_or_else(|| {
            corruption("thumbnail_cache_usage", "quota has no evictable derivative")
        })?;
        discard_tier(connection, &tier_path(dir, &victim, edge)?, &victim, edge)?;
    }
}

fn discard_tier(
    connection: &Connection,
    path: &Path,
    digest: &str,
    edge: u16,
) -> Result<(), LomoError> {
    remove_file(path)?;
    connection
        .execute(
            "DELETE FROM thumbnail WHERE digest = ?1 AND tier = ?2",
            params![digest, edge],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn tier_path(dir: &Path, digest: &str, edge: u16) -> Result<PathBuf, LomoError> {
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
    let tier_dir = match edge {
        GRID_EDGE => "320",
        PREVIEW_EDGE => "1024",
        _ => {
            return Err(validation(
                "thumbnail_cache_tier",
                "unsupported thumbnail tier",
            ));
        }
    };
    Ok(dir.join(tier_dir).join(prefix).join(format!("{hex}.img")))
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

fn stage_tier(path: &Path, bytes: &[u8]) -> Result<NamedTempFile, LomoError> {
    let parent = path
        .parent()
        .ok_or_else(|| corruption("thumbnail_cache_path", "missing tier directory"))?;
    fs::create_dir_all(parent).map_err(cache_io)?;
    let mut file = NamedTempFile::new_in(parent).map_err(cache_io)?;
    file.write_all(bytes).map_err(cache_io)?;
    Ok(file)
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
