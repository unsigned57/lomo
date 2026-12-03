//! Private durable sync state database (`sync.db`) and remote seen-key session.
//!
//! Replaces monolithic 1 MiB JSON baseline/tombstone files and unbounded in-memory
//! remote path-key `HashSet`s with SQLite-backed transactional storage and a
//! temporary B-tree index owned by `lomo-store`.

use std::path::{Path, PathBuf};

use lomo_core::LomoError;
use rusqlite::{
    Connection, OptionalExtension, Transaction, TransactionBehavior, params, params_from_iter,
};

use crate::error::{corruption, from_sqlite, storage, validation};
use crate::schema::BUSY_TIMEOUT_MS;

/// Filename of the private durable sync SQLite database.
pub const SYNC_DB_FILE_NAME: &str = "sync.db";

const SYNC_SCHEMA_VERSION: u32 = 1;

const SYNC_SCHEMA_DDL: &str = r"
CREATE TABLE IF NOT EXISTS sync_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS sync_baseline (
    path TEXT PRIMARY KEY,
    partition_key TEXT NOT NULL,
    content_digest TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    mtime_ms INTEGER NOT NULL,
    remote_etag TEXT,
    updated_at_ms INTEGER NOT NULL,
    raw_entry_json TEXT NOT NULL
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_sync_baseline_partition
    ON sync_baseline(partition_key, path);

CREATE TABLE IF NOT EXISTS sync_tombstone (
    path TEXT PRIMARY KEY,
    deleted_at_ms INTEGER NOT NULL,
    last_digest TEXT,
    raw_entry_json TEXT NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS sync_partition_state (
    partition_key TEXT PRIMARY KEY,
    last_remote_audit_ms INTEGER NOT NULL,
    dirty_flag INTEGER NOT NULL,
    remote_count INTEGER NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS sync_local_partition_witness (
    partition_key TEXT PRIMARY KEY,
    observation TEXT NOT NULL
) WITHOUT ROWID;
";

/// Normalized baseline row persisted in `sync.db`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncBaselineRecord {
    /// Vault-relative canonical path.
    pub path: String,
    /// Partition identifier used for scoped remote audits.
    pub partition_key: String,
    /// Hex/opaque content digest recorded at baseline confirmation.
    pub content_digest: String,
    /// Byte length at baseline confirmation.
    pub size_bytes: u64,
    /// Modification timestamp in epoch milliseconds.
    pub mtime_ms: i64,
    /// Remote opaque token / `ETag` associated with this entry.
    pub remote_etag: Option<String>,
    /// Update timestamp in epoch milliseconds.
    pub updated_at_ms: i64,
    /// Serialized entry payload JSON for lossless boundary round-trips.
    pub raw_entry_json: String,
}

/// Normalized deletion tombstone row persisted in `sync.db`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncTombstoneRecord {
    /// Vault-relative canonical path.
    pub path: String,
    /// Deletion timestamp in epoch milliseconds (0 if unrecorded).
    pub deleted_at_ms: i64,
    /// Last confirmed content digest prior to deletion.
    pub last_digest: Option<String>,
    /// Serialized tombstone payload JSON for lossless boundary round-trips.
    pub raw_entry_json: String,
}

/// Per-partition remote audit state persisted in `sync.db`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncPartitionState {
    /// Partition key.
    pub partition_key: String,
    /// Last remote audit timestamp in epoch milliseconds.
    pub last_remote_audit_ms: i64,
    /// Whether this partition requires follow-up reconciliation.
    pub dirty_flag: bool,
    /// Last observed remote entry count in this partition.
    pub remote_count: u64,
}

/// Owner of private durable sync state in `<sync_root>/sync.db`.
#[derive(Debug)]
pub struct SyncStateStore {
    db_path: PathBuf,
    connection: Connection,
}

impl SyncStateStore {
    /// Lists complete local partition observations from successful prior cycles.
    ///
    /// # Errors
    /// SQLite read failure.
    pub fn local_partition_observations(&self) -> Result<Vec<(String, String)>, LomoError> {
        let mut query = self.connection.prepare(
            "SELECT partition_key, observation FROM sync_local_partition_witness ORDER BY partition_key",
        ).map_err(|error| from_sqlite(&error))?;
        query
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
            .map_err(|error| from_sqlite(&error))?
            .collect::<Result<_, _>>()
            .map_err(|error| from_sqlite(&error))
    }

    /// Persists a completed observation, including authoritative directory absence.
    ///
    /// # Errors
    /// SQLite write failure.
    pub fn update_local_partition_observation(
        &mut self,
        key: &str,
        observation: Option<&str>,
    ) -> Result<(), LomoError> {
        if let Some(observation) = observation {
            self.connection.execute(
                "INSERT INTO sync_local_partition_witness VALUES (?1, ?2)
                 ON CONFLICT(partition_key) DO UPDATE SET observation = excluded.observation",
                params![key, observation],
            )
        } else {
            self.connection.execute(
                "DELETE FROM sync_local_partition_witness WHERE partition_key = ?1",
                [key],
            )
        }
        .map(|_| ())
        .map_err(|error| from_sqlite(&error))
    }

    /// Opens or initializes `sync.db` inside `sync_root`.
    ///
    /// # Errors
    /// Returns [`LomoError`] if `sync_root` cannot be created, SQLite fails to open or
    /// configure WAL/pragmas, or the database reports an unsupported schema version.
    pub fn open(sync_root: &Path) -> Result<Self, LomoError> {
        if sync_root.as_os_str().is_empty() {
            return Err(validation("invalid_sync_root", "sync root path is empty"));
        }
        std::fs::create_dir_all(sync_root).map_err(|error| {
            storage(
                "sync_root_create_failed",
                &format!("create sync root {}: {error}", sync_root.display()),
            )
        })?;
        let db_path = sync_root.join(SYNC_DB_FILE_NAME);
        let mut connection = Connection::open(&db_path).map_err(|error| from_sqlite(&error))?;
        configure_sync_connection(&connection)?;
        ensure_sync_schema(&mut connection)?;
        Ok(Self {
            db_path,
            connection,
        })
    }

    /// Returns the filesystem path to `sync.db`.
    #[must_use]
    pub fn path(&self) -> &Path {
        &self.db_path
    }

    /// Returns `true` if `sync_meta` contains `key`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite read failure.
    pub fn has_meta_key(&self, key: &str) -> Result<bool, LomoError> {
        validate_non_empty_token(key, "invalid_sync_meta_key")?;
        let exists = self
            .connection
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM sync_meta WHERE key = ?1)",
                [key],
                |row| row.get::<_, i64>(0),
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(exists != 0)
    }

    /// Reads an optional value from `sync_meta`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite read failure.
    pub fn read_meta(&self, key: &str) -> Result<Option<String>, LomoError> {
        validate_non_empty_token(key, "invalid_sync_meta_key")?;
        self.connection
            .query_row("SELECT value FROM sync_meta WHERE key = ?1", [key], |row| {
                row.get(0)
            })
            .optional()
            .map_err(|error| from_sqlite(&error))
    }

    /// Writes or replaces a `sync_meta` key/value pair.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn write_meta(&mut self, key: &str, value: &str) -> Result<(), LomoError> {
        validate_non_empty_token(key, "invalid_sync_meta_key")?;
        self.connection
            .execute(
                "INSERT INTO sync_meta (key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                params![key, value],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Returns `true` if baseline metadata or baseline rows have been committed in `sync.db`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on SQLite read failure.
    pub fn has_baseline_state(&self) -> Result<bool, LomoError> {
        if self.has_meta_key("baseline_meta")? {
            return Ok(true);
        }
        let has_rows = self
            .connection
            .query_row("SELECT EXISTS(SELECT 1 FROM sync_baseline)", [], |row| {
                row.get::<_, i64>(0)
            })
            .map_err(|error| from_sqlite(&error))?;
        Ok(has_rows != 0)
    }

    /// Returns `true` if tombstone metadata or tombstone rows have been committed in `sync.db`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on SQLite read failure.
    pub fn has_tombstone_state(&self) -> Result<bool, LomoError> {
        if self.has_meta_key("tombstone_meta")? {
            return Ok(true);
        }
        let has_rows = self
            .connection
            .query_row("SELECT EXISTS(SELECT 1 FROM sync_tombstone)", [], |row| {
                row.get::<_, i64>(0)
            })
            .map_err(|error| from_sqlite(&error))?;
        Ok(has_rows != 0)
    }

    /// Loads all baseline records sorted by canonical `path`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on SQLite query failure or negative stored integer corruption.
    pub fn load_baseline(&self) -> Result<Vec<SyncBaselineRecord>, LomoError> {
        self.load_baseline_with_query(
            "SELECT path, partition_key, content_digest, size_bytes, mtime_ms,
                    remote_etag, updated_at_ms, raw_entry_json FROM sync_baseline ORDER BY path",
            [],
        )
    }

    /// Loads baseline records only inside one canonical directory prefix.
    ///
    /// # Errors
    /// Reports an invalid prefix, SQLite failures or corrupt rows.
    pub fn load_baseline_under(&self, prefix: &str) -> Result<Vec<SyncBaselineRecord>, LomoError> {
        let upper = directory_upper_bound(prefix)?;
        self.load_baseline_with_query(
            "SELECT path, partition_key, content_digest, size_bytes, mtime_ms,
                    remote_etag, updated_at_ms, raw_entry_json FROM sync_baseline
             WHERE path >= ?1 AND path < ?2 ORDER BY path",
            params![prefix, upper],
        )
    }

    /// Reads the serialized baseline for one canonical path.
    /// # Errors
    /// SQLite read failure.
    pub fn baseline_payload(&self, path: &str) -> Result<Option<String>, LomoError> {
        self.connection
            .prepare("SELECT raw_entry_json FROM sync_baseline WHERE path = ?1")
            .and_then(|mut query| query.query_row([path], |row| row.get(0)).optional())
            .map_err(|error| from_sqlite(&error))
    }

    /// Visits indexed local digests without materializing their serialized baseline records.
    ///
    /// # Errors
    /// Reports SQLite, row decode, and visitor failures.
    pub fn visit_baseline_digests(
        &self,
        mut visitor: impl FnMut(String, String) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let mut stmt = self
            .connection
            .prepare("SELECT path, content_digest FROM sync_baseline ORDER BY path")
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
            .map_err(|error| from_sqlite(&error))?;
        for row in rows {
            let (path, digest) = row.map_err(|error| from_sqlite(&error))?;
            visitor(path, digest)?;
        }
        Ok(())
    }

    fn load_baseline_with_query(
        &self,
        sql: &str,
        params: impl rusqlite::Params,
    ) -> Result<Vec<SyncBaselineRecord>, LomoError> {
        let mut stmt = self
            .connection
            .prepare(sql)
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map(params, |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, i64>(4)?,
                    row.get::<_, Option<String>>(5)?,
                    row.get::<_, i64>(6)?,
                    row.get::<_, String>(7)?,
                ))
            })
            .map_err(|error| from_sqlite(&error))?;

        let mut records = Vec::new();
        for row in rows {
            let (
                path,
                partition_key,
                content_digest,
                size_bytes_i64,
                mtime_ms,
                remote_etag,
                updated_at_ms,
                raw_entry_json,
            ) = row.map_err(|error| from_sqlite(&error))?;
            let size_bytes = u64::try_from(size_bytes_i64).map_err(|_error| {
                corruption(
                    "invalid_baseline_size",
                    &format!("negative baseline size_bytes for {path}"),
                )
            })?;
            records.push(SyncBaselineRecord {
                path,
                partition_key,
                content_digest,
                size_bytes,
                mtime_ms,
                remote_etag,
                updated_at_ms,
                raw_entry_json,
            });
        }
        Ok(records)
    }

    /// Returns the total SQLite row changes made on this connection since open.
    #[must_use]
    pub fn total_changes(&self) -> u64 {
        self.connection.total_changes()
    }

    /// Returns the current number of persisted baseline rows.
    ///
    /// # Errors
    /// Returns [`LomoError`] if SQLite fails to query or count exceeds `usize`.
    pub fn count_baseline(&self) -> Result<usize, LomoError> {
        let count_i64 = self
            .connection
            .query_row("SELECT COUNT(*) FROM sync_baseline", [], |row| {
                row.get::<_, i64>(0)
            })
            .map_err(|error| from_sqlite(&error))?;
        usize::try_from(count_i64).map_err(|_error| {
            corruption(
                "invalid_baseline_count",
                "sync_baseline row count out of range",
            )
        })
    }

    /// Atomically replaces the entire `sync_baseline` table.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn replace_baseline(&mut self, records: &[SyncBaselineRecord]) -> Result<(), LomoError> {
        self.replace_baseline_inner(None, records)
    }

    /// Atomically writes `meta_key`/`meta_value` and replaces `sync_baseline` in one transaction.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn replace_baseline_with_meta(
        &mut self,
        meta_key: &str,
        meta_value: &str,
        records: &[SyncBaselineRecord],
    ) -> Result<(), LomoError> {
        validate_non_empty_token(meta_key, "invalid_sync_meta_key")?;
        self.replace_baseline_inner(Some((meta_key, meta_value)), records)
    }

    /// Atomically applies incremental baseline upserts and removals in one transaction without
    /// rewriting untouched rows.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn apply_baseline_delta(
        &mut self,
        meta_entry: Option<(&str, &str)>,
        upserts: &[SyncBaselineRecord],
        removals: &[&str],
    ) -> Result<(), LomoError> {
        if let Some((meta_key, _)) = meta_entry {
            validate_non_empty_token(meta_key, "invalid_sync_meta_key")?;
        }
        validate_baseline_records(upserts)?;
        for path in removals {
            validate_non_empty_token(path, "invalid_baseline_path")?;
        }
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        if let Some((key, value)) = meta_entry {
            upsert_meta_in_tx(&tx, key, value)?;
        }
        if !upserts.is_empty() {
            upsert_baseline_records_in_tx(&tx, upserts)?;
        }
        if !removals.is_empty() {
            let mut stmt = tx
                .prepare("DELETE FROM sync_baseline WHERE path = ?1")
                .map_err(|error| from_sqlite(&error))?;
            for path in removals {
                stmt.execute([path]).map_err(|error| from_sqlite(&error))?;
            }
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    fn replace_baseline_inner(
        &mut self,
        meta_entry: Option<(&str, &str)>,
        records: &[SyncBaselineRecord],
    ) -> Result<(), LomoError> {
        validate_baseline_records(records)?;
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        if let Some((key, value)) = meta_entry {
            upsert_meta_in_tx(&tx, key, value)?;
        }
        tx.execute("DELETE FROM sync_baseline", [])
            .map_err(|error| from_sqlite(&error))?;
        if !records.is_empty() {
            upsert_baseline_records_in_tx(&tx, records)?;
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    /// Loads all tombstone records sorted by canonical `path`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on SQLite query failure.
    pub fn load_tombstones(&self) -> Result<Vec<SyncTombstoneRecord>, LomoError> {
        self.load_tombstones_with_query(
            "SELECT path, deleted_at_ms, last_digest, raw_entry_json FROM sync_tombstone ORDER BY path",
            [],
        )
    }

    /// Loads tombstone records only inside one canonical directory prefix.
    ///
    /// # Errors
    /// Reports an invalid prefix or SQLite read failure.
    pub fn load_tombstones_under(
        &self,
        prefix: &str,
    ) -> Result<Vec<SyncTombstoneRecord>, LomoError> {
        let upper = directory_upper_bound(prefix)?;
        self.load_tombstones_with_query(
            "SELECT path, deleted_at_ms, last_digest, raw_entry_json FROM sync_tombstone
             WHERE path >= ?1 AND path < ?2 ORDER BY path",
            params![prefix, upper],
        )
    }

    fn load_tombstones_with_query(
        &self,
        sql: &str,
        params: impl rusqlite::Params,
    ) -> Result<Vec<SyncTombstoneRecord>, LomoError> {
        let mut stmt = self
            .connection
            .prepare(sql)
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map(params, |row| {
                Ok(SyncTombstoneRecord {
                    path: row.get(0)?,
                    deleted_at_ms: row.get(1)?,
                    last_digest: row.get(2)?,
                    raw_entry_json: row.get(3)?,
                })
            })
            .map_err(|error| from_sqlite(&error))?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|error| from_sqlite(&error))
    }

    /// Atomically replaces the entire `sync_tombstone` table.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn replace_tombstones(&mut self, records: &[SyncTombstoneRecord]) -> Result<(), LomoError> {
        self.replace_tombstones_inner(None, records)
    }

    /// Atomically writes `meta_key`/`meta_value` and replaces `sync_tombstone` in one transaction.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn replace_tombstones_with_meta(
        &mut self,
        meta_key: &str,
        meta_value: &str,
        records: &[SyncTombstoneRecord],
    ) -> Result<(), LomoError> {
        validate_non_empty_token(meta_key, "invalid_sync_meta_key")?;
        self.replace_tombstones_inner(Some((meta_key, meta_value)), records)
    }

    /// Atomically upserts tombstone rows with `meta_key`/`meta_value` without rewriting untouched
    /// tombstones.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn upsert_tombstones_with_meta(
        &mut self,
        meta_key: &str,
        meta_value: &str,
        records: &[SyncTombstoneRecord],
    ) -> Result<(), LomoError> {
        validate_non_empty_token(meta_key, "invalid_sync_meta_key")?;
        for record in records {
            validate_non_empty_token(&record.path, "invalid_tombstone_path")?;
        }
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        upsert_meta_in_tx(&tx, meta_key, meta_value)?;
        if !records.is_empty() {
            upsert_tombstones_in_tx(&tx, records)?;
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    fn replace_tombstones_inner(
        &mut self,
        meta_entry: Option<(&str, &str)>,
        records: &[SyncTombstoneRecord],
    ) -> Result<(), LomoError> {
        for record in records {
            validate_non_empty_token(&record.path, "invalid_tombstone_path")?;
        }
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        if let Some((key, value)) = meta_entry {
            upsert_meta_in_tx(&tx, key, value)?;
        }
        tx.execute("DELETE FROM sync_tombstone", [])
            .map_err(|error| from_sqlite(&error))?;
        if !records.is_empty() {
            upsert_tombstones_in_tx(&tx, records)?;
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    /// Reads partition state for `partition_key`, if present.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation, SQLite query failure, or corrupt integer state.
    pub fn get_partition_state(
        &self,
        partition_key: &str,
    ) -> Result<Option<SyncPartitionState>, LomoError> {
        validate_non_empty_token(partition_key, "invalid_partition_key")?;
        let row = self
            .connection
            .query_row(
                "SELECT partition_key, last_remote_audit_ms, dirty_flag, remote_count
                 FROM sync_partition_state
                 WHERE partition_key = ?1",
                [partition_key],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, i64>(1)?,
                        row.get::<_, i64>(2)?,
                        row.get::<_, i64>(3)?,
                    ))
                },
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        row.map(decode_partition_row).transpose()
    }

    /// Inserts or updates a partition audit state row.
    ///
    /// # Errors
    /// Returns [`LomoError`] on validation or SQLite write failure.
    pub fn upsert_partition_state(&mut self, state: &SyncPartitionState) -> Result<(), LomoError> {
        validate_non_empty_token(&state.partition_key, "invalid_partition_key")?;
        let remote_count_i64 = i64::try_from(state.remote_count).map_err(|_error| {
            validation(
                "partition_count_out_of_range",
                "remote_count overflows SQLite INTEGER",
            )
        })?;
        let dirty_i64 = i64::from(state.dirty_flag);
        self.connection
            .execute(
                "INSERT INTO sync_partition_state (
                     partition_key, last_remote_audit_ms, dirty_flag, remote_count
                 ) VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(partition_key) DO UPDATE SET
                     last_remote_audit_ms = excluded.last_remote_audit_ms,
                     dirty_flag = excluded.dirty_flag,
                     remote_count = excluded.remote_count",
                params![
                    state.partition_key,
                    state.last_remote_audit_ms,
                    dirty_i64,
                    remote_count_i64,
                ],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Lists all partition states ordered by `partition_key`.
    ///
    /// # Errors
    /// Returns [`LomoError`] on SQLite query failure or corrupt row values.
    pub fn list_partition_states(&self) -> Result<Vec<SyncPartitionState>, LomoError> {
        let mut stmt = self
            .connection
            .prepare(
                "SELECT partition_key, last_remote_audit_ms, dirty_flag, remote_count
                 FROM sync_partition_state
                 ORDER BY partition_key ASC",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, i64>(1)?,
                    row.get::<_, i64>(2)?,
                    row.get::<_, i64>(3)?,
                ))
            })
            .map_err(|error| from_sqlite(&error))?;
        let mut states = Vec::new();
        for row in rows {
            states.push(decode_partition_row(
                row.map_err(|error| from_sqlite(&error))?,
            )?);
        }
        Ok(states)
    }
}

/// SQLite `TEMP TABLE`-backed deduplication and membership set for streaming remote listings.
///
/// Avoids holding >100k heap `String` allocations in a `HashSet` while rejecting duplicate
/// remote paths fail-closed.
#[derive(Debug)]
pub struct SyncRemoteSeenSession {
    connection: Connection,
}

/// Disk-backed, generation-scoped local path evidence for one planner cycle.
pub struct SyncLocalInventory {
    connection: Connection,
}

/// Source of one fact in a partition's ordered reconciliation window.
#[derive(Clone, Copy)]
pub enum SyncScopedFact {
    Local,
    Remote,
    Baseline,
    Tombstone,
}

/// One canonical path with its independently observed evidence.
pub struct SyncScopedPath {
    pub path: String,
    pub local: Option<String>,
    pub remote: Option<String>,
    pub baseline: Option<String>,
    pub tombstone: Option<String>,
}

/// File-backed union of the path keys consulted for one complete partition listing.
pub struct SyncScopeInventory(Connection);

/// Reuses one SQLite insert for a streamed source of facts.
pub struct SyncScopeIngest<'a>(rusqlite::Statement<'a>);

impl SyncScopeIngest<'_> {
    /// Records a path once and reports whether this source already recorded it.
    /// # Errors
    /// Scratch database write failure.
    pub fn record(&mut self, path: &str, value: &str) -> Result<bool, LomoError> {
        self.0
            .execute(params![path, value])
            .map(|changed| changed == 1)
            .map_err(|error| from_sqlite(&error))
    }
}

impl SyncScopeInventory {
    /// # Errors
    /// Scratch database initialization failures.
    pub fn open() -> Result<Self, LomoError> {
        let connection = Connection::open("").map_err(|error| from_sqlite(&error))?;
        connection
            .execute_batch(
                "PRAGMA temp_store = FILE;
                 CREATE TEMP TABLE sync_scope (
                     path TEXT PRIMARY KEY, local TEXT, remote TEXT, baseline TEXT, tombstone TEXT
                 ) WITHOUT ROWID;
                 BEGIN;",
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(Self(connection))
    }

    /// Prepares a statement for one evidence source.
    ///
    /// # Errors
    /// Scratch database write failure.
    pub fn ingest(&self, kind: SyncScopedFact) -> Result<SyncScopeIngest<'_>, LomoError> {
        let column = match kind {
            SyncScopedFact::Local => "local",
            SyncScopedFact::Remote => "remote",
            SyncScopedFact::Baseline => "baseline",
            SyncScopedFact::Tombstone => "tombstone",
        };
        let sql = format!(
            "INSERT INTO sync_scope (path, {column}) VALUES (?1, ?2)
             ON CONFLICT(path) DO UPDATE SET {column} = excluded.{column}
             WHERE sync_scope.{column} IS NULL"
        );
        self.0
            .prepare(&sql)
            .map(SyncScopeIngest)
            .map_err(|error| from_sqlite(&error))
    }

    /// Stages a directory prefix or the complete durable path inventories.
    ///
    /// # Errors
    /// Durable or scratch SQLite read/write failures.
    pub fn stage_durable(
        &self,
        state: &SyncStateStore,
        prefix: Option<&str>,
    ) -> Result<(), LomoError> {
        let upper = prefix.map(directory_upper_bound).transpose()?;
        let range = prefix.zip(upper.as_deref());
        let filter = if range.is_some() {
            "WHERE path >= ?1 AND path < ?2"
        } else {
            ""
        };
        for (kind, table) in [
            (SyncScopedFact::Baseline, "sync_baseline"),
            (SyncScopedFact::Tombstone, "sync_tombstone"),
        ] {
            let sql = format!("SELECT path, raw_entry_json FROM {table} {filter} ORDER BY path");
            let mut ingest = self.ingest(kind)?;
            let mut query = state
                .connection
                .prepare(&sql)
                .map_err(|error| from_sqlite(&error))?;
            let mut rows = match range {
                Some((lower, upper)) => query.query(params![lower, upper]),
                None => query.query([]),
            }
            .map_err(|error| from_sqlite(&error))?;
            while let Some((path, value)) = next_digest_row(&mut rows)? {
                ingest.record(&path, &value)?;
            }
        }
        Ok(())
    }

    /// Reads one keyset page and all evidence for those paths.
    ///
    /// # Errors
    /// Scratch database read failure.
    pub fn page(&self, after: &str, size: u32) -> Result<Vec<SyncScopedPath>, LomoError> {
        let mut query = self
            .0
            .prepare(
                "SELECT path, local, remote, baseline, tombstone FROM sync_scope
             WHERE path > ?1 ORDER BY path LIMIT ?2",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = query
            .query_map(params![after, size], |row| {
                Ok(SyncScopedPath {
                    path: row.get(0)?,
                    local: row.get(1)?,
                    remote: row.get(2)?,
                    baseline: row.get(3)?,
                    tombstone: row.get(4)?,
                })
            })
            .map_err(|error| from_sqlite(&error))?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|error| from_sqlite(&error))
    }
}

impl SyncLocalInventory {
    /// # Errors
    /// SQLite scratch storage cannot be opened.
    pub fn open() -> Result<Self, LomoError> {
        let connection = Connection::open("").map_err(|error| from_sqlite(&error))?;
        connection
            .execute_batch(
                "PRAGMA temp_store = FILE;
             CREATE TEMP TABLE local_facts (
                 path TEXT PRIMARY KEY, partition_key TEXT NOT NULL, digest TEXT NOT NULL
             ) WITHOUT ROWID;
             CREATE INDEX local_partition ON local_facts(partition_key, path);
             BEGIN;",
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(Self { connection })
    }

    /// # Errors
    /// Duplicate paths or scratch storage failures.
    pub fn record(&self, path: &str, partition: &str, digest: &str) -> Result<(), LomoError> {
        self.connection
            .prepare("INSERT INTO local_facts(path, partition_key, digest) VALUES (?1, ?2, ?3)")
            .and_then(|mut query| query.execute(params![path, partition, digest]))
            .map(|_| ())
            .map_err(|error| from_sqlite(&error))
    }

    /// # Errors
    /// Scratch read or visitor failures.
    pub fn visit(
        &self,
        partition: Option<&str>,
        mut visitor: impl FnMut(String, String) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let query = match partition {
            Some(_) => {
                "SELECT path, digest FROM local_facts WHERE partition_key = ?1 ORDER BY path"
            }
            None => "SELECT path, digest FROM local_facts ORDER BY path",
        };
        let mut stmt = self
            .connection
            .prepare(query)
            .map_err(|error| from_sqlite(&error))?;
        let mut rows = stmt
            .query(params_from_iter(partition))
            .map_err(|error| from_sqlite(&error))?;
        while let Some(row) = next_digest_row(&mut rows)? {
            visitor(row.0, row.1)?;
        }
        Ok(())
    }

    /// Merges two ordered SQLite cursors and emits differing paths without retaining rows.
    ///
    /// # Errors
    /// Scratch database, durable baseline or visitor failures.
    pub fn visit_changes(
        &self,
        baseline: &SyncStateStore,
        mut visitor: impl FnMut(&str) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let mut local_query = self
            .connection
            .prepare("SELECT path, digest FROM local_facts ORDER BY path")
            .map_err(|error| from_sqlite(&error))?;
        let mut prior_query = baseline
            .connection
            .prepare("SELECT path, content_digest FROM sync_baseline ORDER BY path")
            .map_err(|error| from_sqlite(&error))?;
        let mut local = local_query.query([]).map_err(|error| from_sqlite(&error))?;
        let mut prior = prior_query.query([]).map_err(|error| from_sqlite(&error))?;
        let mut current = next_digest_row(&mut local)?;
        let mut previous = next_digest_row(&mut prior)?;
        loop {
            match (&current, &previous) {
                (Some((a, first)), Some((b, second))) if a == b => {
                    if first != second {
                        visitor(a)?;
                    }
                    current = next_digest_row(&mut local)?;
                    previous = next_digest_row(&mut prior)?;
                }
                (Some((a, _)), Some((b, _))) if a > b => {
                    visitor(b)?;
                    previous = next_digest_row(&mut prior)?;
                }
                (Some((a, _)), _) => {
                    visitor(a)?;
                    current = next_digest_row(&mut local)?;
                }
                (None, Some((b, _))) => {
                    visitor(b)?;
                    previous = next_digest_row(&mut prior)?;
                }
                (None, None) => return Ok(()),
            }
        }
    }
}

fn next_digest_row(rows: &mut rusqlite::Rows<'_>) -> Result<Option<(String, String)>, LomoError> {
    rows.next()
        .and_then(|row| row.map(|row| Ok((row.get(0)?, row.get(1)?))).transpose())
        .map_err(|error| from_sqlite(&error))
}

impl SyncRemoteSeenSession {
    /// Opens an isolated SQLite session with `TEMP TABLE sync_remote_seen`.
    ///
    /// # Errors
    /// Returns [`LomoError`] if SQLite fails to open or initialize the temporary table.
    pub fn open() -> Result<Self, LomoError> {
        let connection = Connection::open("").map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "temp_store", "FILE")
            .map_err(|error| from_sqlite(&error))?;
        connection
            .execute_batch(
                "CREATE TEMP TABLE sync_remote_seen (
                     path TEXT PRIMARY KEY
                 ) WITHOUT ROWID;
                 BEGIN;",
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(Self { connection })
    }

    /// Records `path` as seen during the current remote listing stream.
    ///
    /// Returns `Ok(true)` if newly inserted, or `Ok(false)` if `path` was already recorded.
    ///
    /// # Errors
    /// Returns [`LomoError`] if `path` is empty or SQLite fails to write.
    pub fn record_seen(&mut self, path: &str) -> Result<bool, LomoError> {
        validate_non_empty_token(path, "invalid_remote_seen_path")?;
        let changed = self
            .connection
            .execute(
                "INSERT OR IGNORE INTO temp.sync_remote_seen (path) VALUES (?1)",
                [path],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(changed == 1)
    }

    /// Returns `true` if `path` has been recorded in this session.
    ///
    /// # Errors
    /// Returns [`LomoError`] if `path` is empty or SQLite fails to query.
    pub fn contains(&self, path: &str) -> Result<bool, LomoError> {
        validate_non_empty_token(path, "invalid_remote_seen_path")?;
        let exists = self
            .connection
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM temp.sync_remote_seen WHERE path = ?1)",
                [path],
                |row| row.get::<_, i64>(0),
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(exists != 0)
    }

    /// Returns the total number of distinct remote paths seen in this session.
    ///
    /// # Errors
    /// Returns [`LomoError`] if SQLite fails to query or count exceeds `usize`.
    pub fn count(&self) -> Result<usize, LomoError> {
        let count_i64 = self
            .connection
            .query_row("SELECT COUNT(*) FROM temp.sync_remote_seen", [], |row| {
                row.get::<_, i64>(0)
            })
            .map_err(|error| from_sqlite(&error))?;
        usize::try_from(count_i64).map_err(|_error| {
            corruption(
                "invalid_remote_seen_count",
                "temp.sync_remote_seen row count out of range",
            )
        })
    }
}

fn directory_upper_bound(prefix: &str) -> Result<String, LomoError> {
    let head = prefix
        .strip_suffix('/')
        .filter(|head| !head.is_empty())
        .ok_or_else(|| {
            validation(
                "invalid_sync_partition_prefix",
                "expected a slash-terminated directory",
            )
        })?;
    // SQLite BINARY ordering: '/' and '0' are adjacent bytes.
    Ok(format!("{head}0"))
}

fn configure_sync_connection(connection: &Connection) -> Result<(), LomoError> {
    connection
        .pragma_update(None, "foreign_keys", "ON")
        .map_err(|error| from_sqlite(&error))?;
    connection
        .busy_timeout(std::time::Duration::from_millis(u64::from(BUSY_TIMEOUT_MS)))
        .map_err(|error| from_sqlite(&error))?;
    let _mode: String = connection
        .pragma_update_and_check(None, "journal_mode", "WAL", |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    connection
        .pragma_update(None, "synchronous", "FULL")
        .map_err(|error| from_sqlite(&error))?;
    connection
        .pragma_update(None, "temp_store", "MEMORY")
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn ensure_sync_schema(connection: &mut Connection) -> Result<(), LomoError> {
    let version_i64: i64 = connection
        .query_row("PRAGMA user_version", [], |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    let version = u32::try_from(version_i64).map_err(|_error| {
        corruption(
            "unknown_schema_version",
            "sync.db schema version is negative or out of range",
        )
    })?;
    if version > SYNC_SCHEMA_VERSION {
        return Err(corruption(
            "unknown_schema_version",
            &format!("sync.db schema v{version} is newer than v{SYNC_SCHEMA_VERSION}"),
        ));
    }
    let tx = connection
        .transaction_with_behavior(TransactionBehavior::Immediate)
        .map_err(|error| from_sqlite(&error))?;
    tx.execute_batch(SYNC_SCHEMA_DDL)
        .map_err(|error| from_sqlite(&error))?;
    if version == 0 {
        tx.pragma_update(None, "user_version", SYNC_SCHEMA_VERSION)
            .map_err(|error| from_sqlite(&error))?;
    }
    tx.commit().map_err(|error| from_sqlite(&error))
}

fn validate_baseline_records(records: &[SyncBaselineRecord]) -> Result<(), LomoError> {
    for record in records {
        validate_non_empty_token(&record.path, "invalid_baseline_path")?;
        let _size: i64 = i64::try_from(record.size_bytes).map_err(|_error| {
            validation(
                "baseline_size_out_of_range",
                &format!("size_bytes overflows SQLite INTEGER for {}", record.path),
            )
        })?;
    }
    Ok(())
}

fn upsert_baseline_records_in_tx(
    tx: &Transaction<'_>,
    records: &[SyncBaselineRecord],
) -> Result<(), LomoError> {
    let mut stmt = tx
        .prepare(
            "INSERT INTO sync_baseline (
                 path, partition_key, content_digest, size_bytes,
                 mtime_ms, remote_etag, updated_at_ms, raw_entry_json
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(path) DO UPDATE SET
                 partition_key = excluded.partition_key,
                 content_digest = excluded.content_digest,
                 size_bytes = excluded.size_bytes,
                 mtime_ms = excluded.mtime_ms,
                 remote_etag = excluded.remote_etag,
                 updated_at_ms = excluded.updated_at_ms,
                 raw_entry_json = excluded.raw_entry_json",
        )
        .map_err(|error| from_sqlite(&error))?;
    for record in records {
        let size_i64 = i64::try_from(record.size_bytes).map_err(|_error| {
            validation("baseline_size_out_of_range", "size_bytes overflows i64")
        })?;
        stmt.execute(params![
            record.path,
            record.partition_key,
            record.content_digest,
            size_i64,
            record.mtime_ms,
            record.remote_etag,
            record.updated_at_ms,
            record.raw_entry_json,
        ])
        .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn upsert_tombstones_in_tx(
    tx: &Transaction<'_>,
    records: &[SyncTombstoneRecord],
) -> Result<(), LomoError> {
    let mut stmt = tx
        .prepare(
            "INSERT INTO sync_tombstone (
                 path, deleted_at_ms, last_digest, raw_entry_json
             ) VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(path) DO UPDATE SET
                 deleted_at_ms = excluded.deleted_at_ms,
                 last_digest = excluded.last_digest,
                 raw_entry_json = excluded.raw_entry_json",
        )
        .map_err(|error| from_sqlite(&error))?;
    for record in records {
        stmt.execute(params![
            record.path,
            record.deleted_at_ms,
            record.last_digest,
            record.raw_entry_json,
        ])
        .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn upsert_meta_in_tx(tx: &Transaction<'_>, key: &str, value: &str) -> Result<(), LomoError> {
    tx.execute(
        "INSERT INTO sync_meta (key, value) VALUES (?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        params![key, value],
    )
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn decode_partition_row(row: (String, i64, i64, i64)) -> Result<SyncPartitionState, LomoError> {
    let (partition_key, last_remote_audit_ms, dirty_i64, remote_count_i64) = row;
    let remote_count = u64::try_from(remote_count_i64).map_err(|_error| {
        corruption(
            "invalid_partition_count",
            &format!("negative remote_count for partition {partition_key}"),
        )
    })?;
    Ok(SyncPartitionState {
        partition_key,
        last_remote_audit_ms,
        dirty_flag: dirty_i64 != 0,
        remote_count,
    })
}

fn validate_non_empty_token(value: &str, code: &str) -> Result<(), LomoError> {
    if value.is_empty() || value.chars().any(|ch| ch == '\0') {
        return Err(validation(
            code,
            "sync state identifier must be non-empty without NUL bytes",
        ));
    }
    Ok(())
}

/// Disk-backed temporary buffer for one provider observation. It is discarded with the cycle.
#[derive(Debug)]
pub struct SyncListingPages {
    connection: Connection,
    pages: i64,
}

impl SyncListingPages {
    /// Creates a private temporary database with a bounded SQLite page cache.
    ///
    /// # Errors
    /// Reports SQLite setup failures.
    pub fn open() -> Result<Self, LomoError> {
        let connection = Connection::open("").map_err(|error| from_sqlite(&error))?;
        connection
            .execute_batch(
                "PRAGMA cache_size = -2048;
             PRAGMA temp_store = FILE;
             CREATE TABLE pages (id INTEGER PRIMARY KEY, payload BLOB NOT NULL);",
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(Self {
            connection,
            pages: 0,
        })
    }

    /// Stages an encoded page.
    ///
    /// # Errors
    /// Reports temporary storage failures.
    pub fn append(&mut self, payload: &[u8]) -> Result<(), LomoError> {
        self.connection
            .execute(
                "INSERT INTO pages VALUES (?1, ?2)",
                params![self.pages, payload],
            )
            .map_err(|error| from_sqlite(&error))?;
        self.pages += 1;
        Ok(())
    }

    /// Writes resolved evidence back into an existing observation slot.
    ///
    /// # Errors
    /// Reports missing slots or temporary storage failures.
    pub fn replace(&self, index: usize, payload: &[u8]) -> Result<(), LomoError> {
        let index = i64::try_from(index)
            .map_err(|error| validation("sync_listing_page_index", &error.to_string()))?;
        let changed = self
            .connection
            .execute(
                "UPDATE pages SET payload = ?1 WHERE id = ?2",
                params![payload, index],
            )
            .map_err(|error| from_sqlite(&error))?;
        if changed != 1 {
            return Err(corruption(
                "sync_listing_page_missing",
                "staged observation page disappeared",
            ));
        }
        Ok(())
    }

    /// Reads pages in observation order, with one decoded payload at a time.
    pub fn iter(&self) -> impl Iterator<Item = Result<Vec<u8>, LomoError>> + '_ {
        (0..self.pages).map(|index| {
            self.connection
                .query_row("SELECT payload FROM pages WHERE id = ?1", [index], |row| {
                    row.get(0)
                })
                .map_err(|error| from_sqlite(&error))
        })
    }
}
