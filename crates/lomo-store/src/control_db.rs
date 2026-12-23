//! Device-private `control.db` owner for memo identity, state, zstd delta history, and purges.

use std::cmp::Ordering as CmpOrdering;
use std::collections::{BTreeMap, BTreeSet, BinaryHeap, HashMap, HashSet};
use std::fs;
use std::io::{Cursor, Read};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use lomo_core::LomoError;
use lomo_workspace::{
    HISTORY_RETENTION_REVISIONS, HistoryHead, HistoryRevisionV2, HistoryTombstone, LomoRecordKind,
    MemoId, MemoIdentityMap, RevisionId, SourceFingerprint, StateHead, StateRevisionV2,
    WorkspaceRootId, decode_record, memo_identity_record_path,
};
use rusqlite::backup::Backup;
use rusqlite::{
    Connection, OpenFlags, OptionalExtension, Transaction, TransactionBehavior, params,
};
use serde::{Deserialize, Serialize};

use crate::error::{conflict, corruption, from_sqlite, storage, validation};
use crate::purge::{PurgeRecordV1, decode_purge_record, purge_record_relative_path};
use crate::rebuild::{ScannedHistoryProjection, ScannedMemoProjection, ScannedPinProjection};
use crate::schema::BUSY_TIMEOUT_MS;

/// Filename inside `<state_dir>` for the private control SQLite database.
pub const CONTROL_DB_FILE_NAME: &str = "control.db";
/// Live SQLite schema version of `control.db`.
pub const CONTROL_SCHEMA_VERSION: u32 = 1;

#[derive(Clone, Copy)]
enum LibraryMerge {
    Publish,
    Preflight,
}
/// Number of revisions between standalone zstd keyframes.
pub const KEYFRAME_INTERVAL: u64 = 5;
/// A frozen source/destination pair recovered through the workspace executor.
#[derive(Debug)]
pub struct WorkspaceLayoutMigrationFile {
    pub source_path: String,
    pub destination_path: String,
    pub source_digest: String,
    pub destination_digest: String,
    pub destination_payload: Option<Vec<u8>>,
    pub action: WorkspaceLayoutMigrationAction,
}

/// Physical operation to take for the next migration journal entry.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum WorkspaceLayoutMigrationAction {
    CopyMedia,
    WriteDocument,
    RemoveMedia,
}

impl WorkspaceLayoutMigrationAction {
    const fn order(self) -> i64 {
        match self {
            Self::CopyMedia => 0,
            Self::WriteDocument => 1,
            Self::RemoveMedia => 2,
        }
    }

    fn from_order(order: i64) -> Result<Self, LomoError> {
        match order {
            0 => Ok(Self::CopyMedia),
            1 => Ok(Self::WriteDocument),
            2 => Ok(Self::RemoveMedia),
            _ => Err(corruption(
                "invalid_migration_action",
                "unknown workspace migration action",
            )),
        }
    }
}

/// Maximum retained revisions per memo inside `memo_history_chain`.
pub const MAX_HISTORY_REVISIONS_PER_MEMO: usize = HISTORY_RETENTION_REVISIONS;

const ZSTD_COMPRESSION_LEVEL: i32 = 3;
const MAX_ZSTD_UNCOMPRESSED_BYTES: usize = 32 * 1024 * 1024;
const CODEC_KEYFRAME_V1: &str = "zstd_keyframe_v1";
const CODEC_LINE_DELTA_V1: &str = "zstd_line_delta_v1";
const META_LEGACY_IMPORT_COMPLETED: &str = "legacy_import_completed";
const META_WORKSPACE_LEGACY_IMPORT_COMPLETED: &str = "workspace_legacy_import_completed";

const CONTROL_SCHEMA_DDL: &str = r"
CREATE TABLE IF NOT EXISTS control_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS migration_journal (
    source_path TEXT PRIMARY KEY,
    destination_path TEXT NOT NULL UNIQUE,
    source_digest TEXT NOT NULL,
    destination_digest TEXT NOT NULL,
    destination_payload BLOB,
    action INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_migration_journal_action ON migration_journal(action, source_path);

CREATE TABLE IF NOT EXISTS memo_identity (
    memo_id TEXT PRIMARY KEY,
    source_path TEXT NOT NULL,
    anchor TEXT NOT NULL,
    updated_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_memo_identity_source_path
    ON memo_identity(source_path);

CREATE TABLE IF NOT EXISTS memo_identity_doc (
    source_path TEXT PRIMARY KEY,
    root_id TEXT NOT NULL,
    map_zstd BLOB NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS memo_state (
    memo_id TEXT PRIMARY KEY,
    is_pinned INTEGER NOT NULL,
    pinned_at_ms INTEGER,
    trashed_at_ms INTEGER,
    generation INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    pin_operation_id TEXT,
    trash_operation_id TEXT,
    head_revision_id TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS memo_history_chain (
    memo_id TEXT NOT NULL,
    revision_seq INTEGER NOT NULL,
    revision_id TEXT NOT NULL UNIQUE,
    parent_id TEXT,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    source_path TEXT NOT NULL,
    content_fingerprint TEXT NOT NULL,
    is_keyframe INTEGER NOT NULL,
    PRIMARY KEY (memo_id, revision_seq)
);
CREATE INDEX IF NOT EXISTS idx_memo_history_chain_memo_desc
    ON memo_history_chain(memo_id, revision_seq DESC);

CREATE TABLE IF NOT EXISTS memo_history_blob (
    revision_id TEXT PRIMARY KEY
        REFERENCES memo_history_chain(revision_id) ON DELETE CASCADE,
    base_revision_id TEXT,
    codec TEXT NOT NULL,
    zstd_payload BLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS memo_history_tombstone (
    revision_id TEXT PRIMARY KEY,
    memo_id TEXT NOT NULL,
    pruned_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_memo_history_tombstone_memo
    ON memo_history_tombstone(memo_id);

CREATE TABLE IF NOT EXISTS purged_memo (
    memo_id TEXT PRIMARY KEY,
    purged_at_ms INTEGER NOT NULL,
    reason TEXT
);
";

/// Summary counts returned after streaming a legacy `.lomo/` control directory into `control.db`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LegacyImportSummary {
    pub identities_imported: usize,
    pub states_imported: usize,
    pub history_revisions_imported: usize,
    pub history_tombstones_imported: usize,
    pub purges_imported: usize,
}

/// Durable per-memo pin/trash control state stored in `control.db`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ControlMemoState {
    pub memo_id: String,
    pub is_pinned: bool,
    pub pinned_at_ms: Option<i64>,
    pub trashed_at_ms: Option<i64>,
    pub generation: u64,
    pub updated_at_ms: i64,
    pub pin_operation_id: Option<String>,
    pub trash_operation_id: Option<String>,
    pub head_revision_id: String,
}

/// High-level state transition applied to `memo_state`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ControlStateChange {
    Pin(Option<i64>),
    Trash(i64),
    Restore,
}

/// Decoded and digest-verified history entry returned by `ControlStore`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ControlHistoryEntry {
    pub memo_id: String,
    pub revision_seq: u64,
    pub revision_id: String,
    pub parent_id: Option<String>,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    pub source_path: String,
    pub content_fingerprint: String,
    pub is_keyframe: bool,
    pub content: String,
}

impl From<ControlHistoryEntry> for ScannedHistoryProjection {
    fn from(entry: ControlHistoryEntry) -> Self {
        Self {
            memo_id: entry.memo_id,
            record_id: entry.revision_id,
            revision: entry.revision_seq,
            created_at_ms: entry.created_at_ms,
            content: entry.content,
            file_fingerprint: entry.content_fingerprint,
        }
    }
}

/// Inputs required to append a revision to `ControlStore`.
#[derive(Debug, Clone)]
pub struct AppendHistoryInput<'a> {
    pub memo_id: &'a str,
    pub revision_seq: Option<u64>,
    pub revision_id: Option<&'a str>,
    pub parent_id: Option<&'a str>,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    pub source_path: &'a str,
    pub content: &'a str,
    pub content_fingerprint: &'a str,
    pub pruned_at_ms: i64,
}

/// Device-private SQLite store owning memo identities, states, compressed history chains, and purges.
pub struct ControlStore {
    handle: Arc<()>,
    connection: Connection,
    db_path: PathBuf,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
enum LineDeltaOp {
    Copy { start: usize, count: usize },
    Insert { lines: Vec<String> },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct LineDeltaScript {
    ops: Vec<LineDeltaOp>,
}

#[derive(Debug, Clone)]
struct ChainRowMeta {
    memo_id: String,
    revision_seq: u64,
    revision_id: String,
    parent_id: Option<String>,
    created_at_ms: i64,
    updated_at_ms: i64,
    source_path: String,
    content_fingerprint: String,
    is_keyframe: bool,
    base_revision_id: Option<String>,
    codec: String,
}

#[derive(Debug, Clone)]
struct LegacyHistoryItem {
    revision: HistoryRevisionV2,
    source_path: String,
}

impl ControlStore {
    /// Opens `<state_dir>/control.db`, initializing or validating the WAL-backed control schema.
    ///
    /// # Errors
    /// Propagates filesystem, SQLite, or unsupported-schema failures.
    pub fn open(state_dir: &Path) -> Result<Self, LomoError> {
        fs::create_dir_all(state_dir).map_err(|error| {
            storage(
                "control_dir_create_failed",
                &format!("cannot create state dir {}: {error}", state_dir.display()),
            )
        })?;
        let db_path = state_dir.join(CONTROL_DB_FILE_NAME);
        let mut connection = Connection::open(&db_path).map_err(|error| from_sqlite(&error))?;
        configure_control_connection(&connection)?;
        ensure_control_schema(&mut connection)?;
        Ok(Self {
            handle: Arc::new(()),
            connection,
            db_path,
        })
    }

    pub(crate) fn observation(&self) -> Result<(&Arc<()>, crate::reconcile::Changes), LomoError> {
        Ok((
            &self.handle,
            crate::reconcile::Changes::read(&self.connection)?,
        ))
    }

    /// Filesystem path of the opened `control.db`.
    #[must_use]
    pub fn db_path(&self) -> &Path {
        &self.db_path
    }

    /// Copies the committed control state, including database pages still in the WAL.
    ///
    /// # Errors
    /// Layout migration, SQLite backup, or temporary file failures.
    pub fn backup_snapshot(&self) -> Result<(tempfile::NamedTempFile, u64), LomoError> {
        if self.workspace_layout_migration_active()? {
            return Err(conflict(
                "workspace_migration_active",
                "finish the workspace layout migration before backing up control state",
            ));
        }
        let parent = self.db_path.parent().ok_or_else(|| {
            storage(
                "control_backup_failed",
                "control database has no parent directory",
            )
        })?;
        let file = tempfile::NamedTempFile::new_in(parent)
            .map_err(|error| storage("control_backup_failed", &error.to_string()))?;
        let mut destination = Connection::open(file.path()).map_err(|error| from_sqlite(&error))?;
        Backup::new(&self.connection, &mut destination)
            .and_then(|backup| backup.run_to_completion(128, Duration::ZERO, None))
            .map_err(|error| from_sqlite(&error))?;
        destination
            .pragma_update(None, "journal_mode", "DELETE")
            .map_err(|error| from_sqlite(&error))?;
        destination
            .close()
            .map_err(|(_connection, error)| from_sqlite(&error))?;
        let length = file
            .as_file()
            .metadata()
            .map_err(|error| storage("control_backup_failed", &error.to_string()))?
            .len();
        Ok((file, length))
    }

    /// Checks a restored snapshot before it can become a session's control database.
    ///
    /// # Errors
    /// Invalid schema, corrupt database pages, or unfinished workspace layout migration.
    pub fn validate_backup_snapshot(path: &Path) -> Result<(), LomoError> {
        let connection = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "trusted_schema", "OFF")
            .map_err(|error| from_sqlite(&error))?;
        let version: u32 = connection
            .pragma_query_value(None, "user_version", |row| row.get(0))
            .map_err(|error| from_sqlite(&error))?;
        let expected = Connection::open_in_memory().map_err(|error| from_sqlite(&error))?;
        expected
            .execute_batch(CONTROL_SCHEMA_DDL)
            .map_err(|error| from_sqlite(&error))?;
        if version != CONTROL_SCHEMA_VERSION
            || control_schema(&connection)? != control_schema(&expected)?
        {
            return Err(validation(
                "control_backup_invalid",
                "unsupported control snapshot schema",
            ));
        }
        let check: String = connection
            .query_row("PRAGMA quick_check(1)", [], |row| row.get(0))
            .map_err(|error| from_sqlite(&error))?;
        if check != "ok" {
            return Err(corruption("control_backup_invalid", &check));
        }
        let store = Self {
            handle: Arc::new(()),
            connection,
            db_path: path.to_owned(),
        };
        if store.workspace_layout_migration_active()? {
            return Err(validation(
                "control_backup_invalid",
                "control snapshot has an active layout migration",
            ));
        }
        Ok(())
    }

    /// Installs an already verified control snapshot in a single SQLite backup transaction.
    ///
    /// # Errors
    /// Opening the snapshot or replacing the current control database fails.
    pub fn replace_with_backup_snapshot(&mut self, path: &Path) -> Result<(), LomoError> {
        let source = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)
            .map_err(|error| from_sqlite(&error))?;
        // Backup API writes bypass SQLite total_changes, including a partially failed restore.
        self.handle = Arc::new(());
        Backup::new(&source, &mut self.connection)
            .and_then(|backup| backup.run_to_completion(128, Duration::ZERO, None))
            .map_err(|error| from_sqlite(&error))
    }

    /// Merges verified portable control facts while rejecting divergent records.
    ///
    /// # Errors
    /// Snapshot corruption, incompatible identities/history or SQLite storage failures.
    pub fn merge_library_snapshot(&mut self, path: &Path) -> Result<(), LomoError> {
        self.apply_library_snapshot(path, LibraryMerge::Publish)
    }

    /// Checks an incoming snapshot against local identity, state and history constraints.
    ///
    /// # Errors
    /// Snapshot corruption, conflicts with local records or SQLite storage failures.
    pub fn preflight_library_merge(&self, path: &Path) -> Result<(), LomoError> {
        self.apply_library_snapshot(path, LibraryMerge::Preflight)
    }

    fn apply_library_snapshot(&self, path: &Path, mode: LibraryMerge) -> Result<(), LomoError> {
        Self::validate_backup_snapshot(path)?;
        let mut connection =
            Connection::open(&self.db_path).map_err(|error| from_sqlite(&error))?;
        configure_control_connection(&connection)?;
        connection
            .pragma_update(None, "temp_store", "FILE")
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "trusted_schema", "OFF")
            .map_err(|error| from_sqlite(&error))?;
        let path = path.to_str().ok_or_else(|| {
            validation(
                "control_backup_path_invalid",
                "control snapshot path is not UTF-8",
            )
        })?;
        connection
            .execute("ATTACH DATABASE ?1 AS incoming_library", [path])
            .map_err(|error| from_sqlite(&error))?;
        let tx = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        for table in [
            "memo_identity",
            "memo_identity_doc",
            "memo_state",
            "memo_history_chain",
            "memo_history_blob",
            "memo_history_tombstone",
            "purged_memo",
        ] {
            tx.execute_batch(&format!(
                "INSERT INTO main.{table} SELECT * FROM incoming_library.{table}
                 EXCEPT SELECT * FROM main.{table};"
            ))
            .map_err(|error| {
                if error.sqlite_error_code() == Some(rusqlite::ErrorCode::ConstraintViolation) {
                    conflict(
                        "library_control_conflict",
                        "the receiver has divergent identity, state or history records",
                    )
                } else {
                    from_sqlite(&error)
                }
            })?;
        }
        match mode {
            LibraryMerge::Publish => tx.commit(),
            LibraryMerge::Preflight => tx.rollback(),
        }
        .map_err(|error| from_sqlite(&error))
    }

    /// Loads the device's committed physical layout binding.
    ///
    /// # Errors
    /// SQLite failures and unknown layout tokens are reported.
    pub fn workspace_layout_mode(
        &self,
    ) -> Result<Option<lomo_workspace::WorkspaceLayoutMode>, LomoError> {
        let mode: Option<String> = self
            .connection
            .query_row(
                "SELECT value FROM control_meta WHERE key = 'workspace_layout_mode'",
                [],
                |row| row.get(0),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        mode.as_deref()
            .map(lomo_workspace::WorkspaceLayoutMode::from_token)
            .transpose()
    }

    /// Loads the user's uncommitted layout preference before any user files bind the workspace.
    ///
    /// # Errors
    /// SQLite failures and unknown layout tokens are reported.
    pub fn workspace_layout_preference(
        &self,
    ) -> Result<Option<lomo_workspace::WorkspaceLayoutMode>, LomoError> {
        let mode: Option<String> = self
            .connection
            .query_row(
                "SELECT value FROM control_meta WHERE key = 'workspace_layout_preference'",
                [],
                |row| row.get(0),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        mode.as_deref()
            .map(lomo_workspace::WorkspaceLayoutMode::from_token)
            .transpose()
    }

    /// Updates the uncommitted layout preference while the workspace has no committed layout.
    ///
    /// # Errors
    /// Fails closed with `workspace_layout_conflict` once a layout is committed.
    pub fn set_workspace_layout_preference(
        &mut self,
        mode: lomo_workspace::WorkspaceLayoutMode,
    ) -> Result<(), LomoError> {
        if self.workspace_layout_mode()?.is_some() {
            return Err(conflict(
                "workspace_layout_conflict",
                "workspace layout already established",
            ));
        }
        self.connection
            .execute(
                "INSERT INTO control_meta(key, value) VALUES('workspace_layout_preference', ?1)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                [mode.token()],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Binds a previously unclassified workspace to the observed physical layout.
    ///
    /// # Errors
    /// SQLite failures and conflicting bindings are reported.
    pub fn bind_workspace_layout_mode(
        &mut self,
        mode: lomo_workspace::WorkspaceLayoutMode,
    ) -> Result<(), LomoError> {
        self.connection
            .execute(
                "INSERT INTO control_meta(key, value) VALUES('workspace_layout_mode', ?1)
                 ON CONFLICT(key) DO NOTHING",
                [mode.token()],
            )
            .map_err(|error| from_sqlite(&error))?;
        if self.workspace_layout_mode()? != Some(mode) {
            return Err(conflict(
                "workspace_layout_conflict",
                "physical workspace disagrees with its committed layout mode",
            ));
        }
        self.connection
            .execute(
                "DELETE FROM control_meta WHERE key = 'workspace_layout_preference'",
                [],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Publishes the complete preflight before moving any user file.
    ///
    /// # Errors
    /// Reports conflicting migration state and SQLite failures.
    pub fn begin_workspace_layout_migration(
        &mut self,
        files: impl IntoIterator<Item = Result<WorkspaceLayoutMigrationFile, LomoError>>,
    ) -> Result<(), LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let inserted = tx.execute(
            "INSERT INTO control_meta(key, value) VALUES('workspace_layout_migration', 'active')
             ON CONFLICT(key) DO NOTHING", [],
        ).map_err(|error| from_sqlite(&error))?;
        if inserted != 1 {
            return Err(conflict(
                "workspace_migration_active",
                "a workspace layout migration is already active",
            ));
        }
        {
            let mut insert = tx.prepare(
                "INSERT INTO migration_journal(source_path, destination_path, source_digest, destination_digest,
                 destination_payload, action) VALUES(?1, ?2, ?3, ?4, ?5, ?6)"
            ).map_err(|error| from_sqlite(&error))?;
            for file in files {
                let file = file?;
                insert
                    .execute(params![
                        file.source_path,
                        file.destination_path,
                        file.source_digest,
                        file.destination_digest,
                        file.destination_payload,
                        file.action.order()
                    ])
                    .map_err(|error| from_sqlite(&error))?;
            }
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    /// Counts pending rows in the active layout migration journal.
    ///
    /// # Errors
    /// Reports SQLite failures.
    pub fn workspace_layout_migration_remaining_count(&self) -> Result<u64, LomoError> {
        let count: i64 = self
            .connection
            .query_row("SELECT count(*) FROM migration_journal", [], |row| {
                row.get(0)
            })
            .map_err(|error| from_sqlite(&error))?;
        Ok(u64::try_from(count).unwrap_or(0))
    }

    /// Reads the pending migration, including an active migration with zero remaining rows.
    ///
    /// # Errors
    /// Reports SQLite failures.
    pub fn workspace_layout_migration_active(&self) -> Result<bool, LomoError> {
        self.connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM control_meta WHERE key = 'workspace_layout_migration')",
            [], |row| row.get(0),
        ).map_err(|error| from_sqlite(&error))
    }

    /// Returns the next unacknowledged file without loading the complete journal.
    ///
    /// # Errors
    /// Reports SQLite failures.
    pub fn next_workspace_layout_migration_file(
        &self,
    ) -> Result<Option<WorkspaceLayoutMigrationFile>, LomoError> {
        let row = self.connection.query_row(
            "SELECT source_path, destination_path, source_digest, destination_digest, destination_payload,
                    action FROM migration_journal ORDER BY action, source_path LIMIT 1",
            [], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?, row.get(5)?)),
        ).optional().map_err(|error| from_sqlite(&error))?;
        row.map(
            |(
                source_path,
                destination_path,
                source_digest,
                destination_digest,
                destination_payload,
                action,
            )| {
                Ok(WorkspaceLayoutMigrationFile {
                    source_path,
                    destination_path,
                    source_digest,
                    destination_digest,
                    destination_payload,
                    action: WorkspaceLayoutMigrationAction::from_order(action)?,
                })
            },
        )
        .transpose()
    }

    /// Reconstructs the indexed attachment lookup for the remaining cleanup rows.
    /// The original preflight scratch file may no longer exist after a restart.
    ///
    /// # Errors
    /// Reports invalid ordering, private storage or SQLite errors.
    pub fn workspace_layout_cleanup_plan(
        &self,
        exchange: &Path,
    ) -> Result<crate::WorkspaceLayoutPlan, LomoError> {
        let plan = crate::WorkspaceLayoutPlan::open(exchange)?;
        let mut statement = self.connection.prepare(
            "SELECT source_path, destination_path, source_digest, action FROM migration_journal"
        ).map_err(|error| from_sqlite(&error))?;
        let mut rows = statement.query([]).map_err(|error| from_sqlite(&error))?;
        while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
            let action = row.get(3).map_err(|error| from_sqlite(&error))?;
            if WorkspaceLayoutMigrationAction::from_order(action)?
                != WorkspaceLayoutMigrationAction::RemoveMedia
            {
                return Err(corruption(
                    "invalid_migration_action",
                    "unpublished file before media cleanup",
                ));
            }
            let source: String = row.get(0).map_err(|error| from_sqlite(&error))?;
            let destination: String = row.get(1).map_err(|error| from_sqlite(&error))?;
            let digest: String = row.get(2).map_err(|error| from_sqlite(&error))?;
            plan.add_media(&source, &destination, &digest)?;
        }
        Ok(plan)
    }

    /// Records a verified media copy. The old path remains until all document rewrites finish.
    ///
    /// # Errors
    /// Reports a missing journal row or SQLite failure.
    pub fn workspace_layout_media_copied(&mut self, source: &str) -> Result<(), LomoError> {
        let changed = self
            .connection
            .execute(
                "UPDATE migration_journal SET action = 2
            WHERE source_path = ?1 AND action = 0",
                [source],
            )
            .map_err(|error| from_sqlite(&error))?;
        if changed != 1 {
            return Err(corruption(
                "invalid_migration_action",
                "expected a pending media copy",
            ));
        }
        Ok(())
    }

    /// Atomically transfers a document's identity bindings before the source can be removed.
    ///
    /// # Errors
    /// Reports destination collisions, malformed bindings and SQLite failures.
    pub fn move_workspace_layout_identity(
        &mut self,
        source: &str,
        destination: &MemoIdentityMap,
        updated_at_ms: i64,
    ) -> Result<(), LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let source_removed = tx
            .execute(
                "DELETE FROM memo_identity_doc WHERE source_path = ?1
                 AND NOT EXISTS(SELECT 1 FROM memo_identity_doc WHERE source_path = ?2)",
                [source, destination.path().as_str()],
            )
            .map_err(|error| from_sqlite(&error))?;
        if source_removed != 1 {
            return Err(conflict(
                "workspace_migration_identity_changed",
                "migration source identity changed or destination already has an identity",
            ));
        }
        tx.execute("DELETE FROM memo_identity WHERE source_path = ?1", [source])
            .map_err(|error| from_sqlite(&error))?;
        upsert_identity_map_tx(&tx, destination, updated_at_ms)?;
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    /// Acknowledges a file once physical and identity postconditions have been verified.
    ///
    /// # Errors
    /// Reports SQLite failures.
    pub fn complete_workspace_layout_migration_file(
        &mut self,
        source: &str,
    ) -> Result<(), LomoError> {
        self.connection
            .execute(
                "DELETE FROM migration_journal WHERE source_path = ?1",
                [source],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Commits the new layout and retires the journal in one SQLite transaction.
    ///
    /// # Errors
    /// Reports unfinished work and SQLite failures.
    pub fn finish_workspace_layout_migration(&mut self) -> Result<(), LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let removed = tx
            .execute(
                "DELETE FROM control_meta WHERE key = 'workspace_layout_migration'
               AND NOT EXISTS(SELECT 1 FROM migration_journal)",
                [],
            )
            .map_err(|error| from_sqlite(&error))?;
        if removed != 1 {
            return Err(conflict(
                "workspace_migration_unfinished",
                "the workspace migration is not ready to commit",
            ));
        }
        tx.execute(
            "INSERT INTO control_meta(key, value) VALUES('workspace_layout_mode', 'sharded')
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            [],
        )
        .map_err(|error| from_sqlite(&error))?;
        tx.execute(
            "DELETE FROM control_meta WHERE key = 'workspace_layout_preference'",
            [],
        )
        .map_err(|error| from_sqlite(&error))?;
        tx.execute(
            "INSERT INTO control_meta(key, value) VALUES('workspace_layout_rebuild', 'pending')
            ON CONFLICT(key) DO NOTHING",
            [],
        )
        .map_err(|error| from_sqlite(&error))?;
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    /// Returns whether a committed layout still needs its projection republished.
    ///
    /// # Errors
    /// Reports SQLite failures.
    pub fn workspace_layout_rebuild_pending(&self) -> Result<bool, LomoError> {
        self.connection
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM control_meta
            WHERE key = 'workspace_layout_rebuild')",
                [],
                |row| row.get(0),
            )
            .map_err(|error| from_sqlite(&error))
    }

    /// Acknowledges publication of the projection for the new layout.
    ///
    /// # Errors
    /// Reports SQLite failures.
    pub fn complete_workspace_layout_rebuild(&mut self) -> Result<(), LomoError> {
        self.connection
            .execute(
                "DELETE FROM control_meta WHERE key = 'workspace_layout_rebuild'",
                [],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Returns the decoded [`MemoIdentityMap`] for `(root_id, source_path)` if persisted.
    ///
    /// # Errors
    /// Fails closed on corrupted compression/JSON payloads or root/path mismatches.
    pub fn get_identity_map_for_path(
        &self,
        root_id: WorkspaceRootId,
        source_path: &str,
    ) -> Result<Option<MemoIdentityMap>, LomoError> {
        let row: Option<(String, Vec<u8>)> = self
            .connection
            .query_row(
                "SELECT root_id, map_zstd FROM memo_identity_doc WHERE source_path = ?1",
                params![source_path],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        let Some((stored_root, compressed)) = row else {
            return Ok(None);
        };
        if stored_root != root_id_label(root_id) {
            return Err(corruption(
                "control_identity_root_mismatch",
                "stored identity map belongs to another workspace root",
            ));
        }
        let json = decompress_zstd(&compressed, MAX_ZSTD_UNCOMPRESSED_BYTES)?;
        let map: MemoIdentityMap = serde_json::from_slice(&json).map_err(|error| {
            corruption(
                "control_identity_corrupt",
                &format!("cannot decode identity map from control.db: {error}"),
            )
        })?;
        if map.path().as_str() != source_path || map.root_id() != root_id {
            return Err(corruption(
                "control_identity_path_mismatch",
                "stored identity map disagrees with its row key",
            ));
        }
        Ok(Some(map))
    }

    /// Atomically persists a validated [`MemoIdentityMap`] and its indexed `memo_identity` bindings.
    ///
    /// # Errors
    /// Propagates serialization, compression, and SQLite errors.
    pub fn upsert_identity_map(
        &mut self,
        map: &MemoIdentityMap,
        updated_at_ms: i64,
    ) -> Result<(), LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        upsert_identity_map_tx(&tx, map, updated_at_ms)?;
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    /// Deletes all `memo_identity` rows and document record associated with `source_path`.
    ///
    /// # Errors
    /// Propagates SQLite failures.
    pub fn delete_identities_for_path(&mut self, source_path: &str) -> Result<usize, LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let removed = tx
            .execute(
                "DELETE FROM memo_identity WHERE source_path = ?1",
                params![source_path],
            )
            .map_err(|error| from_sqlite(&error))?;
        let _doc_removed = tx
            .execute(
                "DELETE FROM memo_identity_doc WHERE source_path = ?1",
                params![source_path],
            )
            .map_err(|error| from_sqlite(&error))?;
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(removed)
    }

    /// Reads `(source_path, anchor)` for a single `memo_id` in $O(1)$.
    ///
    /// # Errors
    /// Propagates SQLite failures.
    pub fn get_identity_for_memo(
        &self,
        memo_id: &str,
    ) -> Result<Option<(String, String)>, LomoError> {
        self.connection
            .query_row(
                "SELECT source_path, anchor FROM memo_identity WHERE memo_id = ?1",
                params![memo_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))
    }

    /// Reads the durable control state row for `memo_id`, if any.
    ///
    /// # Errors
    /// Propagates SQLite and generation-width validation errors.
    pub fn get_state(&self, memo_id: &str) -> Result<Option<ControlMemoState>, LomoError> {
        get_state_conn(&self.connection, memo_id)
    }

    /// Applies one pin, trash, or restore state transition and returns the updated row.
    ///
    /// # Errors
    /// Propagates validation or SQLite failures.
    pub fn apply_state_change(
        &mut self,
        memo_id: &str,
        change: ControlStateChange,
        operation_id: &str,
        updated_at_ms: i64,
    ) -> Result<ControlMemoState, LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let state = apply_state_change_tx(&tx, memo_id, change, operation_id, updated_at_ms)?;
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(state)
    }

    /// Sets or clears pin status while preserving existing trash status.
    ///
    /// # Errors
    /// Propagates validation or SQLite failures.
    pub fn set_pin_state(
        &mut self,
        memo_id: &str,
        pinned_at_ms: Option<i64>,
        operation_id: &str,
        updated_at_ms: i64,
    ) -> Result<ControlMemoState, LomoError> {
        self.apply_state_change(
            memo_id,
            ControlStateChange::Pin(pinned_at_ms),
            operation_id,
            updated_at_ms,
        )
    }

    /// Reads and validates every attested row's pin timestamp in `memo_state`.
    ///
    /// # Errors
    /// Fails closed on negative generations, missing positive pin timestamps, or SQLite errors.
    pub fn list_pin_states(&self) -> Result<BTreeMap<String, Option<i64>>, LomoError> {
        let mut out = BTreeMap::new();
        self.visit_pin_states(|memo_id, pin| {
            out.insert(memo_id, pin);
            Ok(())
        })?;
        Ok(out)
    }

    /// Visits one attested pin verdict at a time, ordered by memo identity.
    ///
    /// # Errors
    /// Propagates invalid state, SQLite errors or a rejected row from the visitor.
    pub fn visit_pin_states(
        &self,
        mut visit: impl FnMut(String, Option<i64>) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        let mut stmt = self
            .connection
            .prepare(
                "SELECT memo_id, is_pinned, pinned_at_ms, generation
                 FROM memo_state
                 ORDER BY memo_id ASC",
            )
            .map_err(|error| from_sqlite(&error))?;
        let mut rows = stmt.query([]).map_err(|error| from_sqlite(&error))?;
        while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
            let memo_id: String = row.get(0).map_err(|error| from_sqlite(&error))?;
            let is_pinned: i64 = row.get(1).map_err(|error| from_sqlite(&error))?;
            let pinned_at_ms: Option<i64> = row.get(2).map_err(|error| from_sqlite(&error))?;
            let generation: i64 = row.get(3).map_err(|error| from_sqlite(&error))?;
            if generation < 0 {
                return Err(corruption(
                    "invalid_state_generation",
                    "negative state generation",
                ));
            }
            let resolved = if is_pinned != 0 {
                match pinned_at_ms {
                    Some(ts) if ts > 0 => Some(ts),
                    _ => {
                        return Err(corruption(
                            "invalid_pin_timestamp",
                            "pinned state row missing positive pinned_at_ms",
                        ));
                    }
                }
            } else {
                None
            };
            visit(memo_id, resolved)?;
        }
        Ok(())
    }

    /// Commits one validated scan batch. Existing chains are never reseeded on retry.
    ///
    /// # Errors
    /// Invalid identities, history encoding errors or SQLite failures abort the entire batch.
    pub fn commit_scan_batch(
        &mut self,
        changed_maps: &[MemoIdentityMap],
        memos: &[ScannedMemoProjection],
        updated_at_ms: i64,
    ) -> Result<Vec<ScannedHistoryProjection>, LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        for map in changed_maps {
            upsert_identity_map_tx(&tx, map, updated_at_ms)?;
        }
        let mut seeded = Vec::new();
        for memo in memos {
            if has_history_memo_tx(&tx, &memo.memo_id)? {
                continue;
            }
            let fingerprint = SourceFingerprint::of_bytes(memo.body.as_bytes());
            let entry = append_history_revision_tx(
                &tx,
                &AppendHistoryInput {
                    memo_id: &memo.memo_id,
                    revision_seq: None,
                    revision_id: None,
                    parent_id: None,
                    created_at_ms: memo.chronology_epoch_ms,
                    updated_at_ms: memo.chronology_epoch_ms,
                    source_path: &memo.source_path,
                    content: &memo.body,
                    content_fingerprint: fingerprint.as_str(),
                    pruned_at_ms: memo.chronology_epoch_ms.max(1),
                },
            )?;
            seeded.push(entry.into());
        }
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(seeded)
    }

    /// Lists pinned non-trashed (or pinned) memos by keyset batch (`is_pinned = 1`).
    ///
    /// # Errors
    /// Propagates validation or SQLite failures.
    pub fn list_pins_batched(
        &self,
        limit: usize,
        after_memo_id: Option<&str>,
    ) -> Result<Vec<ScannedPinProjection>, LomoError> {
        if limit == 0 {
            return Err(validation("invalid_limit", "batch limit must be positive"));
        }
        let limit_i64 = i64::try_from(limit)
            .map_err(|_error| validation("invalid_limit", "batch limit exceeds sqlite range"))?;
        let after = after_memo_id.unwrap_or("");
        let mut stmt = self
            .connection
            .prepare(
                "SELECT memo_id, pinned_at_ms, updated_at_ms
                 FROM memo_state
                 WHERE is_pinned = 1 AND memo_id > ?1
                 ORDER BY memo_id ASC
                 LIMIT ?2",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map(params![after, limit_i64], |row| {
                let memo_id: String = row.get(0)?;
                let pinned_at_ms: Option<i64> = row.get(1)?;
                let updated_at_ms: i64 = row.get(2)?;
                Ok(ScannedPinProjection {
                    memo_id,
                    pinned_at_ms: pinned_at_ms.unwrap_or(updated_at_ms),
                })
            })
            .map_err(|error| from_sqlite(&error))?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|error| from_sqlite(&error))
    }

    /// Appends a history revision, compressing with zstd keyframe/line-delta and capping at 20.
    ///
    /// # Errors
    /// Rejects fingerprint mismatches, invalid IDs, compression failures, or SQLite errors.
    pub fn append_history_revision(
        &mut self,
        input: &AppendHistoryInput<'_>,
    ) -> Result<ControlHistoryEntry, LomoError> {
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let entry = append_history_revision_tx(&tx, input)?;
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(entry)
    }

    /// Returns the newest revision (decoded & digest-verified) for `memo_id`.
    ///
    /// # Errors
    /// Fails closed on payload corruption or SQLite error.
    pub fn get_latest_history(
        &self,
        memo_id: &str,
    ) -> Result<Option<ControlHistoryEntry>, LomoError> {
        let row = self
            .connection
            .query_row(
                "SELECT c.memo_id, c.revision_seq, c.revision_id, c.parent_id,
                        c.created_at_ms, c.updated_at_ms, c.source_path,
                        c.content_fingerprint, c.is_keyframe,
                        b.base_revision_id, b.codec
                 FROM memo_history_chain c
                 JOIN memo_history_blob b ON b.revision_id = c.revision_id
                 WHERE c.memo_id = ?1
                 ORDER BY c.revision_seq DESC
                 LIMIT 1",
                params![memo_id],
                row_to_chain_meta,
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        match row {
            None => Ok(None),
            Some(meta) => {
                let content = decode_chain_content(&self.connection, &meta)?;
                Ok(Some(meta.into_entry(content)))
            }
        }
    }

    /// Lists all retained revisions for `memo_id` in descending sequence order, digest-verified.
    ///
    /// # Errors
    /// Fails closed on payload corruption, digest mismatch, or SQLite error.
    pub fn list_history_revisions(
        &self,
        memo_id: &str,
    ) -> Result<Vec<ControlHistoryEntry>, LomoError> {
        let metas = load_memo_chain_metas(&self.connection, memo_id, false)?;
        let mut cache: HashMap<String, String> = HashMap::new();
        let mut entries = Vec::with_capacity(metas.len());
        for meta in metas {
            let content = decode_chain_content_cached(&self.connection, &meta, &mut cache)?;
            entries.push(meta.into_entry(content));
        }
        Ok(entries)
    }

    /// Reads and verifies one revision's full UTF-8 content by `revision_id`.
    ///
    /// # Errors
    /// Fails closed on corrupt compression, broken base keyframe, digest mismatch, or SQLite error.
    pub fn read_history_content(&self, revision_id: &str) -> Result<Option<String>, LomoError> {
        let meta = self
            .connection
            .query_row(
                "SELECT c.memo_id, c.revision_seq, c.revision_id, c.parent_id,
                        c.created_at_ms, c.updated_at_ms, c.source_path,
                        c.content_fingerprint, c.is_keyframe,
                        b.base_revision_id, b.codec
                 FROM memo_history_chain c
                 JOIN memo_history_blob b ON b.revision_id = c.revision_id
                 WHERE c.revision_id = ?1",
                params![revision_id],
                row_to_chain_meta,
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        meta.map_or(Ok(None), |meta| {
            decode_chain_content(&self.connection, &meta).map(Some)
        })
    }

    /// Lists tombstone `revision_id`s recorded for `memo_id`.
    ///
    /// # Errors
    /// Propagates SQLite failures.
    pub fn list_history_tombstones(&self, memo_id: &str) -> Result<Vec<String>, LomoError> {
        let mut stmt = self
            .connection
            .prepare(
                "SELECT revision_id FROM memo_history_tombstone
                 WHERE memo_id = ?1
                 ORDER BY revision_id ASC",
            )
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map(params![memo_id], |row| row.get(0))
            .map_err(|error| from_sqlite(&error))?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|error| from_sqlite(&error))
    }

    /// Streams all retained history revisions in bounded batches for `store.db` projection rebuild.
    ///
    /// Keeps at most one memo's active keyframe decoded in RAM at a time instead of building an
    /// unbounded in-memory history graph.
    ///
    /// # Errors
    /// Fails closed on `batch_size == 0`, corrupt payloads/digests, or callback/SQLite errors.
    pub fn stream_history_for_projection(
        &self,
        batch_size: usize,
        mut on_batch: impl FnMut(&[ScannedHistoryProjection]) -> Result<(), LomoError>,
    ) -> Result<u64, LomoError> {
        if batch_size == 0 {
            return Err(validation("invalid_batch_size", "batch_size must be > 0"));
        }
        let mut stmt = self
            .connection
            .prepare(
                "SELECT c.memo_id, c.revision_seq, c.revision_id, c.created_at_ms,
                        c.content_fingerprint, c.is_keyframe,
                        b.base_revision_id, b.codec, b.zstd_payload
                 FROM memo_history_chain c
                 JOIN memo_history_blob b ON b.revision_id = c.revision_id
                 ORDER BY c.memo_id ASC, c.revision_seq ASC",
            )
            .map_err(|error| from_sqlite(&error))?;
        let mut rows = stmt.query([]).map_err(|error| from_sqlite(&error))?;
        let mut active_memo = String::new();
        let mut keyframes: HashMap<String, String> = HashMap::new();
        let mut batch: Vec<ScannedHistoryProjection> = Vec::with_capacity(batch_size);
        let mut total = 0_u64;
        while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
            let memo_id: String = row.get(0).map_err(|error| from_sqlite(&error))?;
            if memo_id != active_memo {
                keyframes.clear();
                active_memo.clone_from(&memo_id);
            }
            let seq_i64: i64 = row.get(1).map_err(|error| from_sqlite(&error))?;
            let revision_seq = u64::try_from(seq_i64)
                .map_err(|_error| corruption("invalid_revision_seq", "negative revision_seq"))?;
            let revision_id: String = row.get(2).map_err(|error| from_sqlite(&error))?;
            let created_at_ms: i64 = row.get(3).map_err(|error| from_sqlite(&error))?;
            let fingerprint: String = row.get(4).map_err(|error| from_sqlite(&error))?;
            let is_keyframe: i64 = row.get(5).map_err(|error| from_sqlite(&error))?;
            let base_revision_id: Option<String> =
                row.get(6).map_err(|error| from_sqlite(&error))?;
            let codec: String = row.get(7).map_err(|error| from_sqlite(&error))?;
            let payload: Vec<u8> = row.get(8).map_err(|error| from_sqlite(&error))?;

            let content = decode_row_payload(
                &self.connection,
                is_keyframe != 0,
                base_revision_id.as_deref(),
                &codec,
                &payload,
                &fingerprint,
                &mut keyframes,
            )?;
            if is_keyframe != 0 {
                keyframes.insert(revision_id.clone(), content.clone());
            }
            batch.push(ScannedHistoryProjection {
                memo_id,
                record_id: revision_id,
                revision: revision_seq,
                created_at_ms,
                content,
                file_fingerprint: fingerprint,
            });
            total = total.saturating_add(1);
            if batch.len() == batch_size {
                on_batch(&batch)?;
                batch.clear();
            }
        }
        if !batch.is_empty() {
            on_batch(&batch)?;
        }
        Ok(total)
    }

    /// Exports one memo's history entries as `ScannedHistoryProjection` values for projection seeding.
    ///
    /// # Errors
    /// Fails closed on payload corruption or SQLite failures.
    pub fn memo_history_for_projection(
        &self,
        memo_id: &str,
    ) -> Result<Vec<ScannedHistoryProjection>, LomoError> {
        let entries = self.list_history_revisions(memo_id)?;
        Ok(entries
            .into_iter()
            .map(ScannedHistoryProjection::from)
            .collect())
    }

    /// Records a permanent-delete purge tombstone in `purged_memo`.
    ///
    /// # Errors
    /// Rejects invalid memo IDs or non-positive timestamps.
    pub fn record_purged_memo(
        &mut self,
        memo_id: &str,
        purged_at_ms: i64,
        reason: Option<&str>,
    ) -> Result<(), LomoError> {
        validate_memo_id_token(memo_id)?;
        if purged_at_ms <= 0 {
            return Err(validation(
                "invalid_purge_timestamp",
                "purge timestamp must be positive",
            ));
        }
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let _rows = tx
            .execute(
                "INSERT INTO purged_memo(memo_id, purged_at_ms, reason)
                 VALUES(?1, ?2, ?3)
                 ON CONFLICT(memo_id) DO UPDATE SET
                    purged_at_ms = excluded.purged_at_ms,
                    reason = excluded.reason",
                params![memo_id, purged_at_ms, reason],
            )
            .map_err(|error| from_sqlite(&error))?;
        tx.commit().map_err(|error| from_sqlite(&error))
    }

    /// Returns `true` when `memo_id` has a purge tombstone.
    ///
    /// # Errors
    /// Propagates SQLite errors.
    pub fn is_purged(&self, memo_id: &str) -> Result<bool, LomoError> {
        self.connection
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM purged_memo WHERE memo_id = ?1)",
                params![memo_id],
                |row| row.get(0),
            )
            .map_err(|error| from_sqlite(&error))
    }

    /// Returns the set of all permanently purged memo IDs.
    ///
    /// # Errors
    /// Propagates SQLite errors.
    pub fn list_purged_ids(&self) -> Result<BTreeSet<String>, LomoError> {
        let mut stmt = self
            .connection
            .prepare("SELECT memo_id FROM purged_memo ORDER BY memo_id ASC")
            .map_err(|error| from_sqlite(&error))?;
        let rows = stmt
            .query_map([], |row| row.get::<_, String>(0))
            .map_err(|error| from_sqlite(&error))?;
        let mut out = BTreeSet::new();
        for row in rows {
            out.insert(row.map_err(|error| from_sqlite(&error))?);
        }
        Ok(out)
    }

    /// Returns `true` once `import_legacy_lomo_dir` has recorded completion.
    ///
    /// # Errors
    /// Propagates SQLite failures.
    pub fn legacy_import_completed(&self) -> Result<bool, LomoError> {
        legacy_import_completed_conn(&self.connection)
    }

    /// Returns `true` when any legacy `.lomo/{identity,purged,state,history}` subtree exists.
    #[must_use]
    pub fn has_legacy_lomo_subtrees(lomo_root: &Path) -> bool {
        legacy_subtree_paths(lomo_root)
            .iter()
            .any(|dir| dir.exists())
    }

    /// Removes legacy `.lomo/` subtrees once `legacy_import_completed` is durably recorded.
    ///
    /// # Errors
    /// Rejects cleanup before import completion or propagates filesystem errors.
    pub fn cleanup_legacy_lomo_dir(&self, lomo_root: &Path) -> Result<(), LomoError> {
        if !self.legacy_import_completed()? {
            return Err(validation(
                "legacy_import_incomplete",
                "cannot clean legacy control directory before migration completes",
            ));
        }
        cleanup_legacy_subtrees(lomo_root, &legacy_subtree_paths(lomo_root))
    }

    /// Streams legacy `.lomo/{identity/v1, purged/v1, state/v2, history/v2}` files into `control.db`
    /// in bounded transactions of `batch_size`, verifying checksums/identities fail-closed and
    /// removing imported legacy trees only after commit.
    ///
    /// When `legacy_import_completed` is already recorded, skips `.rec` decoding completely and
    /// finishes idempotent subtree cleanup so interrupted cleanup never stalls recovery.
    ///
    /// # Errors
    /// Rejects `batch_size == 0`, corrupt/tampered `.rec` records, or SQLite/filesystem errors.
    pub fn import_legacy_lomo_dir(
        &mut self,
        lomo_root: &Path,
        batch_size: usize,
    ) -> Result<LegacyImportSummary, LomoError> {
        let stop = AtomicBool::new(false);
        let (summary, _finished) =
            self.import_legacy_lomo_dir_with_stop(lomo_root, batch_size, &stop, true)?;
        Ok(summary)
    }

    /// Streams legacy `.lomo/` import with cooperative `stop` between batches and optional cleanup.
    ///
    /// Returns `(summary, true)` when import reached completion (or was already completed), or
    /// `(summary, false)` when interrupted cleanly by `stop` before finishing all subtrees.
    ///
    /// # Errors
    /// Rejects `batch_size == 0`, corrupt/tampered `.rec` records, or SQLite/filesystem errors.
    pub fn import_legacy_lomo_dir_with_stop(
        &mut self,
        lomo_root: &Path,
        batch_size: usize,
        stop: &AtomicBool,
        run_cleanup: bool,
    ) -> Result<(LegacyImportSummary, bool), LomoError> {
        if batch_size == 0 {
            return Err(validation("invalid_batch_size", "batch_size must be > 0"));
        }
        let subtrees = legacy_subtree_paths(lomo_root);
        if self.legacy_import_completed()? {
            if run_cleanup {
                cleanup_legacy_subtrees(lomo_root, &subtrees)?;
            }
            return Ok((LegacyImportSummary::default(), true));
        }
        if !subtrees.iter().any(|dir| dir.exists()) {
            return Ok((LegacyImportSummary::default(), true));
        }
        let (summary, finished) =
            self.import_legacy_records(&PrivateLegacyRecords, &subtrees, batch_size, stop)?;
        if finished {
            mark_legacy_import_done(&self.connection, META_LEGACY_IMPORT_COMPLETED)?;
            if run_cleanup {
                cleanup_legacy_subtrees(lomo_root, &subtrees)?;
            }
        }
        Ok((summary, finished))
    }

    /// Imports retired records exposed by a workspace capability without changing the originals.
    ///
    /// # Errors
    /// Propagates invalid record evidence, provider and private database failures.
    pub fn import_workspace_legacy_records(
        &mut self,
        source: &dyn LegacyRecordSource,
        stop: &AtomicBool,
    ) -> Result<(), LomoError> {
        if self.workspace_legacy_import_completed()? || stop.load(Ordering::Acquire) {
            return Ok(());
        }
        // Only the retired subtrees route to the documents capability. Probing
        // the private .lomo parent cannot establish absence on that provider.
        let subtrees = legacy_subtree_paths(Path::new(lomo_workspace::LOMO_DIR_NAME));
        let (.., finished) = self.import_legacy_records(source, &subtrees, 64, stop)?;
        if finished {
            mark_legacy_import_done(&self.connection, META_WORKSPACE_LEGACY_IMPORT_COMPLETED)?;
        }
        Ok(())
    }

    /// Whether the capability-backed legacy records already have a durable import verdict.
    /// # Errors
    /// Propagates control database read failures.
    pub fn workspace_legacy_import_completed(&self) -> Result<bool, LomoError> {
        legacy_import_done(&self.connection, META_WORKSPACE_LEGACY_IMPORT_COMPLETED)
    }

    fn import_legacy_records(
        &mut self,
        source: &dyn LegacyRecordSource,
        subtrees: &[PathBuf; 4],
        batch_size: usize,
        stop: &AtomicBool,
    ) -> Result<(LegacyImportSummary, bool), LomoError> {
        let [identity_dir, purged_dir, state_dir, history_dir] = subtrees;
        let mut summary = LegacyImportSummary::default();
        if source.exists(identity_dir)? {
            let (count, finished) = import_legacy_identities(
                &mut self.connection,
                source,
                identity_dir,
                batch_size,
                stop,
            )?;
            summary.identities_imported = count;
            if !finished {
                return Ok((summary, false));
            }
        }
        if source.exists(purged_dir)? {
            let (count, finished) =
                import_legacy_purges(&mut self.connection, source, purged_dir, batch_size, stop)?;
            summary.purges_imported = count;
            if !finished {
                return Ok((summary, false));
            }
        }
        if source.exists(state_dir)? {
            let (count, finished) =
                import_legacy_states(&mut self.connection, source, state_dir, batch_size, stop)?;
            summary.states_imported = count;
            if !finished {
                return Ok((summary, false));
            }
        }
        if source.exists(history_dir)? {
            let (revs, tombs, finished) =
                import_legacy_history(&mut self.connection, source, history_dir, batch_size, stop)?;
            summary.history_revisions_imported = revs;
            summary.history_tombstones_imported = tombs;
            if !finished {
                return Ok((summary, false));
            }
        }
        Ok((summary, true))
    }

    /// Imports the single legacy `.lomo/identity/v1/<hash>.rec` binding for `source_path` on demand.
    ///
    /// # Errors
    /// Fails closed on path validation, corrupt legacy records, or SQLite errors.
    pub fn import_legacy_identity_for_path(
        &mut self,
        lomo_root: &Path,
        root_id: WorkspaceRootId,
        source_path: &str,
    ) -> Result<bool, LomoError> {
        if self.legacy_import_completed()?
            || self
                .get_identity_map_for_path(root_id, source_path)?
                .is_some()
        {
            return Ok(false);
        }
        let logical = lomo_workspace::WorkspaceRelativePath::parse(source_path)?;
        let expected_rel = memo_identity_record_path(root_id, &logical)?;
        let rel_under_lomo = expected_rel
            .as_str()
            .strip_prefix(".lomo/")
            .unwrap_or(expected_rel.as_str());
        let record_path = lomo_root.join(rel_under_lomo);
        if !record_path.exists() {
            return Ok(false);
        }
        let stem = Path::new(expected_rel.as_str())
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("");
        let bytes = read_legacy_bytes(&record_path)?;
        let map = MemoIdentityMap::decode(&bytes)?;
        validate_legacy_identity_stem(&map, stem)?;
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        let inserted = if has_identity_doc_tx(&tx, source_path)? {
            false
        } else {
            upsert_identity_map_tx(&tx, &map, 0)?;
            true
        };
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(inserted)
    }

    /// Imports the single legacy `.lomo/state/v2/heads/<memo_id>.rec` entry on demand.
    ///
    /// # Errors
    /// Fails closed on memo ID validation, corrupt state records, or SQLite errors.
    pub fn import_legacy_state_for_memo(
        &mut self,
        lomo_root: &Path,
        memo_id: &str,
    ) -> Result<bool, LomoError> {
        validate_memo_id_token(memo_id)?;
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        if legacy_import_completed_conn(&tx)? || get_state_conn(&tx, memo_id)?.is_some() {
            return Ok(false);
        }
        let state_dir = lomo_root.join("state/v2");
        let head_path = state_dir.join("heads").join(format!("{memo_id}.rec"));
        if !head_path.exists() {
            return Ok(false);
        }
        let objects_dir = state_dir.join("objects");
        let state =
            decode_legacy_state_entry(&PrivateLegacyRecords, &head_path, memo_id, &objects_dir)?;
        upsert_memo_state_legacy_tx(&tx, &state)?;
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(true)
    }

    /// Imports the single legacy `.lomo/history/v2/heads/<memo_id>.rec` chain on demand.
    ///
    /// # Errors
    /// Fails closed on memo ID validation, corrupt history records, or SQLite errors.
    pub fn import_legacy_history_for_memo(
        &mut self,
        lomo_root: &Path,
        memo_id: &str,
        source_path: &str,
    ) -> Result<bool, LomoError> {
        validate_memo_id_token(memo_id)?;
        let tx = self
            .connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        if legacy_import_completed_conn(&tx)? || has_history_memo_tx(&tx, memo_id)? {
            return Ok(false);
        }
        let history_dir = lomo_root.join("history/v2");
        let head_path = history_dir.join("heads").join(format!("{memo_id}.rec"));
        if !head_path.exists() {
            return Ok(false);
        }
        let objects_dir = history_dir.join("objects");
        let resolved_source = if source_path.is_empty() {
            lookup_identity_source_path_tx(&tx, memo_id)?.unwrap_or_else(String::new)
        } else {
            source_path.to_owned()
        };
        let imported = import_single_legacy_history_head_tx(
            &tx,
            &PrivateLegacyRecords,
            &head_path,
            memo_id,
            &objects_dir,
            &resolved_source,
        )?;
        tx.commit().map_err(|error| from_sqlite(&error))?;
        Ok(imported > 0)
    }
}

fn legacy_subtree_paths(lomo_root: &Path) -> [PathBuf; 4] {
    [
        lomo_root.join("identity/v1"),
        lomo_root.join("purged/v1"),
        lomo_root.join("state/v2"),
        lomo_root.join("history/v2"),
    ]
}

fn legacy_import_completed_conn(connection: &Connection) -> Result<bool, LomoError> {
    legacy_import_done(connection, META_LEGACY_IMPORT_COMPLETED)
}

fn legacy_import_done(connection: &Connection, key: &str) -> Result<bool, LomoError> {
    let value: Option<String> = connection
        .query_row(
            "SELECT value FROM control_meta WHERE key = ?1",
            [key],
            |row| row.get(0),
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    Ok(value.as_deref() == Some("1"))
}

impl ChainRowMeta {
    fn into_entry(self, content: String) -> ControlHistoryEntry {
        ControlHistoryEntry {
            memo_id: self.memo_id,
            revision_seq: self.revision_seq,
            revision_id: self.revision_id,
            parent_id: self.parent_id,
            created_at_ms: self.created_at_ms,
            updated_at_ms: self.updated_at_ms,
            source_path: self.source_path,
            content_fingerprint: self.content_fingerprint,
            is_keyframe: self.is_keyframe,
            content,
        }
    }
}

fn control_schema(connection: &Connection) -> Result<Vec<String>, LomoError> {
    let mut statement = connection
        .prepare("SELECT sql FROM sqlite_schema WHERE sql IS NOT NULL ORDER BY name")
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map([], |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    rows.collect::<Result<_, _>>()
        .map_err(|error| from_sqlite(&error))
}

fn configure_control_connection(connection: &Connection) -> Result<(), LomoError> {
    connection
        .pragma_update(None, "foreign_keys", "ON")
        .map_err(|error| from_sqlite(&error))?;
    connection
        .busy_timeout(Duration::from_millis(u64::from(BUSY_TIMEOUT_MS)))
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

fn ensure_control_schema(connection: &mut Connection) -> Result<(), LomoError> {
    let version_i64: i64 = connection
        .query_row("PRAGMA user_version", [], |row| row.get(0))
        .map_err(|error| from_sqlite(&error))?;
    let version = u32::try_from(version_i64).map_err(|_error| {
        corruption(
            "unknown_schema_version",
            "control.db schema version is negative or out of range",
        )
    })?;
    if version > CONTROL_SCHEMA_VERSION {
        return Err(corruption(
            "unknown_schema_version",
            &format!("control.db schema v{version} is newer than v{CONTROL_SCHEMA_VERSION}"),
        ));
    }
    let tx = connection
        .transaction_with_behavior(TransactionBehavior::Immediate)
        .map_err(|error| from_sqlite(&error))?;
    tx.execute_batch(CONTROL_SCHEMA_DDL)
        .map_err(|error| from_sqlite(&error))?;
    if version == 0 {
        tx.pragma_update(None, "user_version", CONTROL_SCHEMA_VERSION)
            .map_err(|error| from_sqlite(&error))?;
    }
    tx.commit().map_err(|error| from_sqlite(&error))
}

fn validate_memo_id_token(memo_id: &str) -> Result<(), LomoError> {
    if memo_id.is_empty()
        || memo_id.len() > 512
        || memo_id.chars().any(char::is_control)
        || memo_id.contains('/')
        || memo_id.contains('\\')
    {
        return Err(validation(
            "invalid_memo_id",
            "memo identity is empty, oversized, or contains unsafe characters",
        ));
    }
    Ok(())
}

const fn root_id_label(root: WorkspaceRootId) -> &'static str {
    match root {
        WorkspaceRootId::Notes => "notes",
        WorkspaceRootId::Images => "images",
        WorkspaceRootId::Audio => "audio",
    }
}

fn upsert_identity_map_tx(
    tx: &Transaction<'_>,
    map: &MemoIdentityMap,
    updated_at_ms: i64,
) -> Result<(), LomoError> {
    let source_path = map.path().as_str();
    let root_id = root_id_label(map.root_id());
    let json = serde_json::to_vec(map).map_err(|error| {
        validation(
            "control_identity_encode_failed",
            &format!("cannot serialize MemoIdentityMap: {error}"),
        )
    })?;
    let compressed = compress_zstd(&json)?;
    let _del = tx
        .prepare_cached("DELETE FROM memo_identity WHERE source_path = ?1")
        .and_then(|mut stmt| stmt.execute(params![source_path]))
        .map_err(|error| from_sqlite(&error))?;
    let _doc = tx
        .prepare_cached(
            "INSERT INTO memo_identity_doc(source_path, root_id, map_zstd, updated_at_ms)
             VALUES(?1, ?2, ?3, ?4)
             ON CONFLICT(source_path) DO UPDATE SET
                root_id = excluded.root_id,
                map_zstd = excluded.map_zstd,
                updated_at_ms = excluded.updated_at_ms",
        )
        .and_then(|mut stmt| stmt.execute(params![source_path, root_id, compressed, updated_at_ms]))
        .map_err(|error| from_sqlite(&error))?;
    let mut insert = tx
        .prepare_cached(
            "INSERT INTO memo_identity(memo_id, source_path, anchor, updated_at_ms)
             VALUES(?1, ?2, ?3, ?4)
             ON CONFLICT(memo_id) DO UPDATE SET
                source_path = excluded.source_path,
                anchor = excluded.anchor,
                updated_at_ms = excluded.updated_at_ms",
        )
        .map_err(|error| from_sqlite(&error))?;
    for binding in map.bindings() {
        let anchor = serde_json::to_string(binding.locator()).map_err(|error| {
            validation(
                "control_anchor_encode_failed",
                &format!("cannot serialize locator anchor: {error}"),
            )
        })?;
        let _rows = insert
            .execute(params![
                binding.memo_id().as_str(),
                source_path,
                anchor,
                updated_at_ms,
            ])
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn get_state_conn(conn: &Connection, memo_id: &str) -> Result<Option<ControlMemoState>, LomoError> {
    let row = conn
        .query_row(
            "SELECT memo_id, is_pinned, pinned_at_ms, trashed_at_ms, generation,
                    updated_at_ms, pin_operation_id, trash_operation_id, head_revision_id
             FROM memo_state
             WHERE memo_id = ?1",
            params![memo_id],
            |row| {
                let is_pinned: i64 = row.get(1)?;
                let gen_i64: i64 = row.get(4)?;
                Ok((
                    row.get::<_, String>(0)?,
                    is_pinned != 0,
                    row.get::<_, Option<i64>>(2)?,
                    row.get::<_, Option<i64>>(3)?,
                    gen_i64,
                    row.get::<_, i64>(5)?,
                    row.get::<_, Option<String>>(6)?,
                    row.get::<_, Option<String>>(7)?,
                    row.get::<_, String>(8)?,
                ))
            },
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    row.map(
        |(
            memo_id,
            is_pinned,
            pinned_at_ms,
            trashed_at_ms,
            gen_i64,
            updated_at_ms,
            pin_operation_id,
            trash_operation_id,
            head_revision_id,
        )| {
            let generation = u64::try_from(gen_i64).map_err(|_error| {
                corruption("invalid_state_generation", "negative state generation")
            })?;
            Ok(ControlMemoState {
                memo_id,
                is_pinned,
                pinned_at_ms,
                trashed_at_ms,
                generation,
                updated_at_ms,
                pin_operation_id,
                trash_operation_id,
                head_revision_id,
            })
        },
    )
    .transpose()
}

fn apply_state_change_tx(
    tx: &Transaction<'_>,
    memo_id: &str,
    change: ControlStateChange,
    operation_id: &str,
    updated_at_ms: i64,
) -> Result<ControlMemoState, LomoError> {
    validate_memo_id_token(memo_id)?;
    let previous = get_state_conn(tx, memo_id)?;
    if let Some(prev) = &previous {
        let already_applied = match change {
            ControlStateChange::Pin(ts) => {
                prev.pin_operation_id.as_deref() == Some(operation_id) && prev.pinned_at_ms == ts
            }
            ControlStateChange::Trash(ts) => {
                prev.trash_operation_id.as_deref() == Some(operation_id)
                    && prev.trashed_at_ms == Some(ts)
            }
            ControlStateChange::Restore => {
                prev.trash_operation_id.as_deref() == Some(operation_id)
                    && prev.trashed_at_ms.is_none()
            }
        };
        if already_applied {
            return Ok(prev.clone());
        }
    }
    let (pinned_at_ms, trashed_at_ms, pin_op, trash_op, next_gen) = match change {
        ControlStateChange::Pin(ts) => (
            ts,
            previous.as_ref().and_then(|s| s.trashed_at_ms),
            Some(operation_id.to_owned()),
            previous.as_ref().and_then(|s| s.trash_operation_id.clone()),
            previous
                .as_ref()
                .map_or(1, |s| s.generation.saturating_add(1)),
        ),
        ControlStateChange::Trash(ts) => (
            previous.as_ref().and_then(|s| s.pinned_at_ms),
            Some(ts),
            previous.as_ref().and_then(|s| s.pin_operation_id.clone()),
            Some(operation_id.to_owned()),
            previous
                .as_ref()
                .map_or(1, |s| s.generation.saturating_add(1)),
        ),
        ControlStateChange::Restore => (
            previous.as_ref().and_then(|s| s.pinned_at_ms),
            None,
            previous.as_ref().and_then(|s| s.pin_operation_id.clone()),
            Some(operation_id.to_owned()),
            previous
                .as_ref()
                .map_or(1, |s| s.generation.saturating_add(1)),
        ),
    };
    let state = ControlMemoState {
        memo_id: memo_id.to_owned(),
        is_pinned: pinned_at_ms.is_some(),
        pinned_at_ms,
        trashed_at_ms,
        generation: next_gen,
        updated_at_ms,
        pin_operation_id: pin_op,
        trash_operation_id: trash_op,
        head_revision_id: String::new(),
    };
    upsert_memo_state_tx(tx, &state)?;
    Ok(state)
}

fn upsert_memo_state_tx(tx: &Transaction<'_>, state: &ControlMemoState) -> Result<(), LomoError> {
    let gen_i64 = i64::try_from(state.generation)
        .map_err(|_error| validation("state_generation_overflow", "generation exceeds sqlite"))?;
    let _rows = tx
        .execute(
            "INSERT INTO memo_state(
                 memo_id, is_pinned, pinned_at_ms, trashed_at_ms, generation,
                 updated_at_ms, pin_operation_id, trash_operation_id, head_revision_id
             )
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(memo_id) DO UPDATE SET
                 is_pinned = excluded.is_pinned,
                 pinned_at_ms = excluded.pinned_at_ms,
                 trashed_at_ms = excluded.trashed_at_ms,
                 generation = excluded.generation,
                 updated_at_ms = excluded.updated_at_ms,
                 pin_operation_id = excluded.pin_operation_id,
                 trash_operation_id = excluded.trash_operation_id,
                 head_revision_id = excluded.head_revision_id",
            params![
                state.memo_id,
                i64::from(state.is_pinned),
                state.pinned_at_ms,
                state.trashed_at_ms,
                gen_i64,
                state.updated_at_ms,
                state.pin_operation_id,
                state.trash_operation_id,
                state.head_revision_id,
            ],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn append_history_revision_tx(
    tx: &Transaction<'_>,
    input: &AppendHistoryInput<'_>,
) -> Result<ControlHistoryEntry, LomoError> {
    validate_memo_id_token(input.memo_id)?;
    let actual_digest = SourceFingerprint::of_bytes(input.content.as_bytes());
    if actual_digest.as_str() != input.content_fingerprint {
        return Err(validation(
            "history_content_digest_mismatch",
            "history revision content does not match declared fingerprint",
        ));
    }
    let existing = load_memo_chain_metas(tx, input.memo_id, true)?;
    let computed_id = resolve_revision_id(input, &existing)?;
    if let Some(dup) = existing.iter().find(|row| row.revision_id == computed_id) {
        if dup.content_fingerprint != input.content_fingerprint {
            return Err(corruption(
                "history_revision_id_collision",
                "existing revision_id holds different content fingerprint",
            ));
        }
        return Ok(dup.clone().into_entry(input.content.to_owned()));
    }
    let next_seq = resolve_next_history_seq(&existing, input.revision_seq)?;
    let parent_id = input
        .parent_id
        .map(str::to_owned)
        .or_else(|| existing.last().map(|last| last.revision_id.clone()));
    let latest_keyframe = existing.iter().rev().find(|row| row.is_keyframe);
    let force_keyframe =
        existing.is_empty() || next_seq % KEYFRAME_INTERVAL == 0 || latest_keyframe.is_none();

    let encoded = encode_history_payload(tx, input.content, force_keyframe, latest_keyframe)?;

    insert_chain_and_blob_tx(
        tx,
        &ChainInsertRow {
            memo_id: input.memo_id,
            revision_seq: next_seq,
            revision_id: &computed_id,
            parent_id: parent_id.as_deref(),
            created_at_ms: input.created_at_ms,
            updated_at_ms: input.updated_at_ms,
            source_path: input.source_path,
            content_fingerprint: input.content_fingerprint,
            is_keyframe: encoded.is_keyframe,
            base_revision_id: encoded.base_revision_id.as_deref(),
            codec: encoded.codec,
            payload: &encoded.payload,
        },
    )?;

    let mut updated_chain = existing;
    updated_chain.push(ChainRowMeta {
        memo_id: input.memo_id.to_owned(),
        revision_seq: next_seq,
        revision_id: computed_id.clone(),
        parent_id: parent_id.clone(),
        created_at_ms: input.created_at_ms,
        updated_at_ms: input.updated_at_ms,
        source_path: input.source_path.to_owned(),
        content_fingerprint: input.content_fingerprint.to_owned(),
        is_keyframe: encoded.is_keyframe,
        base_revision_id: encoded.base_revision_id,
        codec: encoded.codec.to_owned(),
    });
    enforce_history_retention_tx(tx, input.memo_id, &updated_chain, input.pruned_at_ms)?;

    Ok(ControlHistoryEntry {
        memo_id: input.memo_id.to_owned(),
        revision_seq: next_seq,
        revision_id: computed_id,
        parent_id,
        created_at_ms: input.created_at_ms,
        updated_at_ms: input.updated_at_ms,
        source_path: input.source_path.to_owned(),
        content_fingerprint: input.content_fingerprint.to_owned(),
        is_keyframe: encoded.is_keyframe,
        content: input.content.to_owned(),
    })
}

struct EncodedHistoryPayload {
    is_keyframe: bool,
    base_revision_id: Option<String>,
    codec: &'static str,
    payload: Vec<u8>,
}

fn resolve_next_history_seq(
    existing: &[ChainRowMeta],
    requested: Option<u64>,
) -> Result<u64, LomoError> {
    let min_next_seq = existing
        .last()
        .map_or(1_u64, |last| last.revision_seq.saturating_add(1));
    if let Some(explicit) = requested {
        if explicit == 0 || explicit < min_next_seq {
            return Err(validation(
                "invalid_revision_seq",
                "explicit revision_seq must be positive and strictly monotonic",
            ));
        }
        return Ok(explicit);
    }
    Ok(min_next_seq)
}

fn encode_history_payload(
    tx: &Transaction<'_>,
    content: &str,
    force_keyframe: bool,
    latest_keyframe: Option<&ChainRowMeta>,
) -> Result<EncodedHistoryPayload, LomoError> {
    if !force_keyframe && let Some(base_meta) = latest_keyframe {
        let base_content = decode_chain_content(tx, base_meta)?;
        let delta = encode_line_delta(&base_content, content)?;
        return Ok(EncodedHistoryPayload {
            is_keyframe: false,
            base_revision_id: Some(base_meta.revision_id.clone()),
            codec: CODEC_LINE_DELTA_V1,
            payload: delta,
        });
    }
    Ok(EncodedHistoryPayload {
        is_keyframe: true,
        base_revision_id: None,
        codec: CODEC_KEYFRAME_V1,
        payload: compress_zstd(content.as_bytes())?,
    })
}

fn resolve_revision_id(
    input: &AppendHistoryInput<'_>,
    existing: &[ChainRowMeta],
) -> Result<String, LomoError> {
    if let Some(explicit) = input.revision_id {
        if explicit.is_empty() || explicit.len() > 128 || explicit.chars().any(char::is_control) {
            return Err(validation(
                "invalid_revision_id",
                "explicit revision_id is empty, oversized, or contains controls",
            ));
        }
        return Ok(explicit.to_owned());
    }
    let parent_id = input
        .parent_id
        .map(str::to_owned)
        .or_else(|| existing.last().map(|last| last.revision_id.clone()));
    let parent_refs = parent_id.as_deref().map_or_else(Vec::new, |raw| {
        RevisionId::parse(raw).map_or_else(|_| Vec::new(), |parsed| vec![parsed])
    });
    Ok(
        RevisionId::compute(input.memo_id, &parent_refs, input.content_fingerprint, "")
            .as_str()
            .to_owned(),
    )
}

struct ChainInsertRow<'a> {
    memo_id: &'a str,
    revision_seq: u64,
    revision_id: &'a str,
    parent_id: Option<&'a str>,
    created_at_ms: i64,
    updated_at_ms: i64,
    source_path: &'a str,
    content_fingerprint: &'a str,
    is_keyframe: bool,
    base_revision_id: Option<&'a str>,
    codec: &'a str,
    payload: &'a [u8],
}

fn insert_chain_and_blob_tx(
    tx: &Transaction<'_>,
    row: &ChainInsertRow<'_>,
) -> Result<(), LomoError> {
    let seq_i64 = i64::try_from(row.revision_seq)
        .map_err(|_error| validation("revision_seq_overflow", "revision_seq exceeds sqlite"))?;
    let _chain = tx
        .prepare_cached(
            "INSERT INTO memo_history_chain(
                 memo_id, revision_seq, revision_id, parent_id,
                 created_at_ms, updated_at_ms, source_path,
                 content_fingerprint, is_keyframe
             )
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                row.memo_id,
                seq_i64,
                row.revision_id,
                row.parent_id,
                row.created_at_ms,
                row.updated_at_ms,
                row.source_path,
                row.content_fingerprint,
                i64::from(row.is_keyframe),
            ])
        })
        .map_err(|error| from_sqlite(&error))?;
    let _blob = tx
        .prepare_cached(
            "INSERT INTO memo_history_blob(revision_id, base_revision_id, codec, zstd_payload)
             VALUES(?1, ?2, ?3, ?4)",
        )
        .and_then(|mut stmt| {
            stmt.execute(params![
                row.revision_id,
                row.base_revision_id,
                row.codec,
                row.payload
            ])
        })
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn enforce_history_retention_tx(
    tx: &Transaction<'_>,
    memo_id: &str,
    chain: &[ChainRowMeta],
    pruned_at_ms: i64,
) -> Result<(), LomoError> {
    if chain.len() <= MAX_HISTORY_REVISIONS_PER_MEMO {
        return Ok(());
    }
    let evict_count = chain.len() - MAX_HISTORY_REVISIONS_PER_MEMO;
    let evicted = chain
        .get(..evict_count)
        .ok_or_else(|| corruption("retention_slice_invalid", "eviction slice out of bounds"))?;
    let surviving = chain
        .get(evict_count..)
        .ok_or_else(|| corruption("retention_slice_invalid", "surviving slice out of bounds"))?;

    let evicted_ids: HashSet<&str> = evicted.iter().map(|row| row.revision_id.as_str()).collect();
    let orphaned: Vec<&ChainRowMeta> = surviving
        .iter()
        .filter(|row| {
            !row.is_keyframe
                && row
                    .base_revision_id
                    .as_deref()
                    .is_none_or(|base| evicted_ids.contains(base))
        })
        .collect();

    if let Some((first_orphan, rest_orphans)) = orphaned.split_first() {
        let mut decoded_orphans = Vec::with_capacity(orphaned.len());
        let base_decoded = decode_chain_content(tx, first_orphan)?;
        for meta in rest_orphans {
            decoded_orphans.push((*meta, decode_chain_content(tx, meta)?));
        }
        let promoted_payload = compress_zstd(base_decoded.as_bytes())?;
        promote_to_keyframe_tx(tx, &first_orphan.revision_id, &promoted_payload)?;

        for (meta, content) in decoded_orphans {
            let delta = encode_line_delta(&base_decoded, &content)?;
            reanchor_delta_tx(tx, &meta.revision_id, &first_orphan.revision_id, &delta)?;
        }
    }

    let prune_ts = if pruned_at_ms > 0 { pruned_at_ms } else { 1 };
    for old in evicted {
        let _tomb = tx
            .execute(
                "INSERT OR IGNORE INTO memo_history_tombstone(revision_id, memo_id, pruned_at_ms)
                 VALUES(?1, ?2, ?3)",
                params![old.revision_id, memo_id, prune_ts],
            )
            .map_err(|error| from_sqlite(&error))?;
        let _del = tx
            .execute(
                "DELETE FROM memo_history_chain WHERE revision_id = ?1",
                params![old.revision_id],
            )
            .map_err(|error| from_sqlite(&error))?;
    }
    Ok(())
}

fn promote_to_keyframe_tx(
    tx: &Transaction<'_>,
    revision_id: &str,
    payload: &[u8],
) -> Result<(), LomoError> {
    let _c = tx
        .execute(
            "UPDATE memo_history_chain SET is_keyframe = 1 WHERE revision_id = ?1",
            params![revision_id],
        )
        .map_err(|error| from_sqlite(&error))?;
    let _b = tx
        .execute(
            "UPDATE memo_history_blob
             SET base_revision_id = NULL, codec = ?2, zstd_payload = ?3
             WHERE revision_id = ?1",
            params![revision_id, CODEC_KEYFRAME_V1, payload],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn reanchor_delta_tx(
    tx: &Transaction<'_>,
    revision_id: &str,
    new_base_id: &str,
    payload: &[u8],
) -> Result<(), LomoError> {
    let _b = tx
        .execute(
            "UPDATE memo_history_blob
             SET base_revision_id = ?2, codec = ?3, zstd_payload = ?4
             WHERE revision_id = ?1",
            params![revision_id, new_base_id, CODEC_LINE_DELTA_V1, payload],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn row_to_chain_meta(row: &rusqlite::Row<'_>) -> rusqlite::Result<ChainRowMeta> {
    let seq_i64: i64 = row.get(1)?;
    let revision_seq = u64::try_from(seq_i64).unwrap_or(0);
    let is_kf_i64: i64 = row.get(8)?;
    Ok(ChainRowMeta {
        memo_id: row.get(0)?,
        revision_seq,
        revision_id: row.get(2)?,
        parent_id: row.get(3)?,
        created_at_ms: row.get(4)?,
        updated_at_ms: row.get(5)?,
        source_path: row.get(6)?,
        content_fingerprint: row.get(7)?,
        is_keyframe: is_kf_i64 != 0,
        base_revision_id: row.get(9)?,
        codec: row.get(10)?,
    })
}

fn load_memo_chain_metas(
    conn: &Connection,
    memo_id: &str,
    ascending: bool,
) -> Result<Vec<ChainRowMeta>, LomoError> {
    let sql = if ascending {
        "SELECT c.memo_id, c.revision_seq, c.revision_id, c.parent_id,
                c.created_at_ms, c.updated_at_ms, c.source_path,
                c.content_fingerprint, c.is_keyframe,
                b.base_revision_id, b.codec
         FROM memo_history_chain c
         JOIN memo_history_blob b ON b.revision_id = c.revision_id
         WHERE c.memo_id = ?1
         ORDER BY c.revision_seq ASC"
    } else {
        "SELECT c.memo_id, c.revision_seq, c.revision_id, c.parent_id,
                c.created_at_ms, c.updated_at_ms, c.source_path,
                c.content_fingerprint, c.is_keyframe,
                b.base_revision_id, b.codec
         FROM memo_history_chain c
         JOIN memo_history_blob b ON b.revision_id = c.revision_id
         WHERE c.memo_id = ?1
         ORDER BY c.revision_seq DESC"
    };
    let mut stmt = conn
        .prepare_cached(sql)
        .map_err(|error| from_sqlite(&error))?;
    let rows = stmt
        .query_map(params![memo_id], row_to_chain_meta)
        .map_err(|error| from_sqlite(&error))?;
    let mut metas = Vec::new();
    for row in rows {
        let meta = row.map_err(|error| from_sqlite(&error))?;
        if meta.revision_seq == 0 {
            return Err(corruption(
                "invalid_revision_seq",
                "history revision sequence must be positive",
            ));
        }
        metas.push(meta);
    }
    Ok(metas)
}

fn decode_chain_content(conn: &Connection, meta: &ChainRowMeta) -> Result<String, LomoError> {
    let mut cache = HashMap::new();
    decode_chain_content_cached(conn, meta, &mut cache)
}

fn decode_chain_content_cached(
    conn: &Connection,
    meta: &ChainRowMeta,
    keyframe_cache: &mut HashMap<String, String>,
) -> Result<String, LomoError> {
    let payload: Vec<u8> = conn
        .query_row(
            "SELECT zstd_payload FROM memo_history_blob WHERE revision_id = ?1",
            params![meta.revision_id],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    let decoded = decode_row_payload(
        conn,
        meta.is_keyframe,
        meta.base_revision_id.as_deref(),
        &meta.codec,
        &payload,
        &meta.content_fingerprint,
        keyframe_cache,
    )?;
    if meta.is_keyframe {
        keyframe_cache.insert(meta.revision_id.clone(), decoded.clone());
    }
    Ok(decoded)
}

fn decode_row_payload(
    conn: &Connection,
    is_keyframe: bool,
    base_revision_id: Option<&str>,
    codec: &str,
    payload: &[u8],
    expected_fingerprint: &str,
    keyframe_cache: &mut HashMap<String, String>,
) -> Result<String, LomoError> {
    let text = match codec {
        CODEC_KEYFRAME_V1 if is_keyframe && base_revision_id.is_none() => {
            let bytes = decompress_zstd(payload, MAX_ZSTD_UNCOMPRESSED_BYTES)?;
            String::from_utf8(bytes).map_err(|error| {
                corruption(
                    "history_keyframe_non_utf8",
                    &format!("keyframe payload is not UTF-8: {error}"),
                )
            })?
        }
        CODEC_LINE_DELTA_V1 if !is_keyframe => {
            let base_id = base_revision_id.ok_or_else(|| {
                corruption(
                    "history_delta_missing_base",
                    "line delta row lacks base_revision_id",
                )
            })?;
            let base_text = if let Some(cached) = keyframe_cache.get(base_id) {
                cached.clone()
            } else {
                let loaded = load_raw_keyframe(conn, base_id)?;
                keyframe_cache.insert(base_id.to_owned(), loaded.clone());
                loaded
            };
            apply_line_delta(&base_text, payload)?
        }
        _ => {
            return Err(corruption(
                "history_unknown_codec",
                &format!("unsupported or mismatched history codec: {codec}"),
            ));
        }
    };
    let actual_fp = SourceFingerprint::of_bytes(text.as_bytes());
    if actual_fp.as_str() != expected_fingerprint {
        return Err(corruption(
            "history_content_digest_mismatch",
            "reconstructed history content failed SHA-256 verification",
        ));
    }
    Ok(text)
}

fn load_raw_keyframe(conn: &Connection, revision_id: &str) -> Result<String, LomoError> {
    let row: Option<(i64, String, Vec<u8>)> = conn
        .query_row(
            "SELECT c.is_keyframe, b.codec, b.zstd_payload
             FROM memo_history_chain c
             JOIN memo_history_blob b ON b.revision_id = c.revision_id
             WHERE c.revision_id = ?1",
            params![revision_id],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .optional()
        .map_err(|error| from_sqlite(&error))?;
    let (is_kf, codec, payload) = row.ok_or_else(|| {
        corruption(
            "history_base_keyframe_missing",
            "referenced history base keyframe is absent",
        )
    })?;
    if is_kf == 0 || codec != CODEC_KEYFRAME_V1 {
        return Err(corruption(
            "history_base_not_keyframe",
            "referenced history base revision is not a standalone keyframe",
        ));
    }
    let bytes = decompress_zstd(&payload, MAX_ZSTD_UNCOMPRESSED_BYTES)?;
    String::from_utf8(bytes).map_err(|error| {
        corruption(
            "history_keyframe_non_utf8",
            &format!("base keyframe payload is not UTF-8: {error}"),
        )
    })
}

fn compress_zstd(bytes: &[u8]) -> Result<Vec<u8>, LomoError> {
    zstd::stream::encode_all(Cursor::new(bytes), ZSTD_COMPRESSION_LEVEL).map_err(|error| {
        storage(
            "zstd_compress_failed",
            &format!("zstd compression failed: {error}"),
        )
    })
}

fn decompress_zstd(payload: &[u8], max_bytes: usize) -> Result<Vec<u8>, LomoError> {
    let mut decoder = zstd::stream::read::Decoder::new(Cursor::new(payload)).map_err(|error| {
        corruption(
            "zstd_decode_init_failed",
            &format!("cannot open zstd stream: {error}"),
        )
    })?;
    let limit = u64::try_from(max_bytes.saturating_add(1))
        .map_err(|_error| validation("zstd_limit_overflow", "max decompressed cap overflow"))?;
    let mut out = Vec::new();
    decoder
        .by_ref()
        .take(limit)
        .read_to_end(&mut out)
        .map_err(|error| {
            corruption(
                "zstd_decompress_failed",
                &format!("corrupt zstd payload: {error}"),
            )
        })?;
    if out.len() > max_bytes {
        return Err(corruption(
            "zstd_payload_too_large",
            "decompressed zstd payload exceeds safety bound",
        ));
    }
    Ok(out)
}

fn split_lines_preserving_endings(text: &str) -> Vec<&str> {
    if text.is_empty() {
        Vec::new()
    } else {
        text.split_inclusive('\n').collect()
    }
}

fn encode_line_delta(base: &str, target: &str) -> Result<Vec<u8>, LomoError> {
    let base_lines = split_lines_preserving_endings(base);
    let target_lines = split_lines_preserving_endings(target);
    let prefix = base_lines
        .iter()
        .zip(&target_lines)
        .take_while(|(b, t)| b == t)
        .count();
    let base_rem = base_lines.get(prefix..).unwrap_or(&[]);
    let target_rem = target_lines.get(prefix..).unwrap_or(&[]);
    let suffix = base_rem
        .iter()
        .rev()
        .zip(target_rem.iter().rev())
        .take_while(|(b, t)| b == t)
        .count();

    let base_mid_end = base_lines.len().saturating_sub(suffix);
    let target_mid_end = target_lines.len().saturating_sub(suffix);
    let base_mid = base_lines.get(prefix..base_mid_end).unwrap_or(&[]);
    let target_mid = target_lines.get(prefix..target_mid_end).unwrap_or(&[]);

    let mut ops = Vec::new();
    if prefix > 0 {
        ops.push(LineDeltaOp::Copy {
            start: 0,
            count: prefix,
        });
    }
    emit_middle_delta(base_mid, prefix, target_mid, &mut ops);
    if suffix > 0 {
        push_copy_op(&mut ops, base_mid_end, suffix);
    }
    let json = serde_json::to_vec(&LineDeltaScript { ops }).map_err(|error| {
        corruption(
            "history_delta_encode_failed",
            &format!("cannot encode delta script: {error}"),
        )
    })?;
    compress_zstd(&json)
}

fn emit_middle_delta(
    base_mid: &[&str],
    base_offset: usize,
    target_mid: &[&str],
    ops: &mut Vec<LineDeltaOp>,
) {
    if target_mid.is_empty() {
        return;
    }
    if base_mid.is_empty() {
        ops.push(LineDeltaOp::Insert {
            lines: target_mid.iter().map(|s| (*s).to_owned()).collect(),
        });
        return;
    }
    let mut positions: HashMap<&str, Vec<usize>> = HashMap::new();
    for (idx, line) in base_mid.iter().enumerate() {
        positions.entry(*line).or_default().push(idx);
    }
    let mut base_cursor = 0_usize;
    let mut target_cursor = 0_usize;
    let mut pending_insert: Vec<String> = Vec::new();

    while let Some(target_line) = target_mid.get(target_cursor).copied() {
        let matched = positions.get(target_line).and_then(|list| {
            let pos_idx = list.partition_point(|idx| *idx < base_cursor);
            list.get(pos_idx).copied()
        });
        if let Some(mut base_pos) = matched {
            if !pending_insert.is_empty() {
                ops.push(LineDeltaOp::Insert {
                    lines: std::mem::take(&mut pending_insert),
                });
            }
            let copy_start = base_offset.saturating_add(base_pos);
            let mut copy_len = 0_usize;
            while let (Some(bl), Some(tl)) = (
                base_mid.get(base_pos),
                target_mid.get(target_cursor.saturating_add(copy_len)),
            ) {
                if bl == tl {
                    base_pos = base_pos.saturating_add(1);
                    copy_len = copy_len.saturating_add(1);
                } else {
                    break;
                }
            }
            push_copy_op(ops, copy_start, copy_len);
            base_cursor = base_pos;
            target_cursor = target_cursor.saturating_add(copy_len);
        } else {
            pending_insert.push(target_line.to_owned());
            target_cursor = target_cursor.saturating_add(1);
        }
    }
    if !pending_insert.is_empty() {
        ops.push(LineDeltaOp::Insert {
            lines: pending_insert,
        });
    }
}

fn push_copy_op(ops: &mut Vec<LineDeltaOp>, start: usize, count: usize) {
    if count == 0 {
        return;
    }
    if let Some(LineDeltaOp::Copy {
        start: prev_start,
        count: prev_count,
    }) = ops.last_mut()
        && prev_start.saturating_add(*prev_count) == start
    {
        *prev_count = prev_count.saturating_add(count);
        return;
    }
    ops.push(LineDeltaOp::Copy { start, count });
}

fn apply_line_delta(base: &str, compressed_delta: &[u8]) -> Result<String, LomoError> {
    let raw = decompress_zstd(compressed_delta, MAX_ZSTD_UNCOMPRESSED_BYTES)?;
    let script: LineDeltaScript = serde_json::from_slice(&raw).map_err(|error| {
        corruption(
            "history_delta_decode_failed",
            &format!("corrupt line delta script: {error}"),
        )
    })?;
    let base_lines = split_lines_preserving_endings(base);
    let mut out = String::new();
    for op in script.ops {
        match op {
            LineDeltaOp::Copy { start, count } => {
                let end = start.checked_add(count).ok_or_else(|| {
                    corruption("history_delta_bounds", "line delta copy range overflow")
                })?;
                let slice = base_lines.get(start..end).ok_or_else(|| {
                    corruption("history_delta_bounds", "line delta copy out of bounds")
                })?;
                for line in slice {
                    out.push_str(line);
                }
            }
            LineDeltaOp::Insert { lines } => {
                for line in lines {
                    out.push_str(&line);
                }
            }
        }
    }
    Ok(out)
}

/// Read-only record observations supplied by a private directory or a mounted workspace.
pub trait LegacyRecordSource {
    /// Observes whether a validated relative source path exists.
    ///
    /// # Errors
    /// Provider or filesystem observation failures.
    fn exists(&self, path: &Path) -> Result<bool, LomoError>;

    /// Reads one size-bounded record.
    ///
    /// # Errors
    /// Missing, oversized or unreadable records.
    fn read(&self, path: &Path) -> Result<Vec<u8>, LomoError>;

    /// Visits regular files in a single directory. A visitor returning false ends the walk.
    ///
    /// # Errors
    /// Unexpected directory entries, observation failures, or a rejected record.
    fn visit_files(
        &self,
        directory: &Path,
        visit: &mut dyn FnMut(PathBuf) -> Result<bool, LomoError>,
    ) -> Result<(), LomoError>;
}

struct PrivateLegacyRecords;

impl LegacyRecordSource for PrivateLegacyRecords {
    fn exists(&self, path: &Path) -> Result<bool, LomoError> {
        path.try_exists()
            .map_err(|error| storage("legacy_stat_failed", &error.to_string()))
    }

    fn read(&self, path: &Path) -> Result<Vec<u8>, LomoError> {
        read_legacy_bytes(path)
    }

    fn visit_files(
        &self,
        directory: &Path,
        visit: &mut dyn FnMut(PathBuf) -> Result<bool, LomoError>,
    ) -> Result<(), LomoError> {
        let entries = fs::read_dir(directory)
            .map_err(|error| storage("legacy_dir_read_failed", &error.to_string()))?;
        for entry in entries {
            let entry =
                entry.map_err(|error| storage("legacy_dir_entry_failed", &error.to_string()))?;
            let kind = entry
                .file_type()
                .map_err(|error| storage("legacy_stat_failed", &error.to_string()))?;
            if !kind.is_file() {
                return Err(corruption(
                    "legacy_record_unexpected_entry",
                    &format!("expected regular .rec file at {}", entry.path().display()),
                ));
            }
            if !visit(entry.path())? {
                break;
            }
        }
        Ok(())
    }
}

fn for_each_dir_batch(
    source: &dyn LegacyRecordSource,
    dir: &Path,
    batch_size: usize,
    stop: &AtomicBool,
    mut on_batch: impl FnMut(&[(PathBuf, String)]) -> Result<(), LomoError>,
) -> Result<bool, LomoError> {
    let mut batch = Vec::with_capacity(batch_size);
    source.visit_files(dir, &mut |path| {
        if stop.load(Ordering::Acquire) {
            return Ok(false);
        }
        let stem = legacy_record_stem(&path)?;
        batch.push((path, stem));
        if batch.len() == batch_size {
            on_batch(&batch)?;
            batch.clear();
        }
        Ok(!stop.load(Ordering::Acquire))
    })?;
    if stop.load(Ordering::Acquire) {
        return Ok(false);
    }
    if !batch.is_empty() {
        on_batch(&batch)?;
    }
    Ok(!stop.load(Ordering::Acquire))
}

fn legacy_record_stem(path: &Path) -> Result<String, LomoError> {
    let name = path
        .file_name()
        .and_then(std::ffi::OsStr::to_str)
        .ok_or_else(|| {
            corruption(
                "legacy_record_non_utf8",
                "legacy record filename is not UTF-8",
            )
        })?;
    let Some(stem) = name.strip_suffix(".rec") else {
        return Err(corruption(
            "legacy_record_extension",
            &format!(
                "unexpected non-.rec file in legacy tree: {}",
                path.display()
            ),
        ));
    };
    if stem.is_empty() {
        return Err(corruption(
            "legacy_record_empty_stem",
            "legacy record stem is empty",
        ));
    }
    Ok(stem.to_owned())
}

fn read_legacy_bytes(path: &Path) -> Result<Vec<u8>, LomoError> {
    let read_error = |error: std::io::Error| {
        storage(
            "legacy_record_read_failed",
            &format!("cannot read {}: {error}", path.display()),
        )
    };
    let mut bytes = Vec::new();
    fs::File::open(path)
        .map_err(read_error)?
        .take((lomo_workspace::LOMO_MAX_RECORD_BYTES + 1) as u64)
        .read_to_end(&mut bytes)
        .map_err(read_error)?;
    if bytes.len() > lomo_workspace::LOMO_MAX_RECORD_BYTES {
        return Err(corruption(
            "legacy_record_too_large",
            "legacy record exceeds the codec limit",
        ));
    }
    Ok(bytes)
}

fn has_identity_doc_tx(tx: &Transaction<'_>, source_path: &str) -> Result<bool, LomoError> {
    tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM memo_identity_doc WHERE source_path = ?1)",
        params![source_path],
        |row| row.get(0),
    )
    .map_err(|error| from_sqlite(&error))
}

fn has_history_memo_tx(tx: &Transaction<'_>, memo_id: &str) -> Result<bool, LomoError> {
    tx.prepare_cached("SELECT EXISTS(SELECT 1 FROM memo_history_chain WHERE memo_id = ?1)")
        .and_then(|mut stmt| stmt.query_row(params![memo_id], |row| row.get(0)))
        .map_err(|error| from_sqlite(&error))
}

fn current_max_history_seq_tx(tx: &Transaction<'_>, memo_id: &str) -> Result<u64, LomoError> {
    let raw: Option<i64> = tx
        .query_row(
            "SELECT MAX(revision_seq) FROM memo_history_chain WHERE memo_id = ?1",
            params![memo_id],
            |row| row.get(0),
        )
        .map_err(|error| from_sqlite(&error))?;
    raw.map_or(Ok(0), |val| {
        u64::try_from(val)
            .map_err(|_error| corruption("invalid_revision_seq", "negative revision_seq"))
    })
}

fn lookup_identity_source_path_tx(
    tx: &Transaction<'_>,
    memo_id: &str,
) -> Result<Option<String>, LomoError> {
    tx.query_row(
        "SELECT source_path FROM memo_identity WHERE memo_id = ?1",
        params![memo_id],
        |row| row.get::<_, String>(0),
    )
    .optional()
    .map_err(|error| from_sqlite(&error))
}

fn validate_legacy_identity_stem(map: &MemoIdentityMap, stem: &str) -> Result<(), LomoError> {
    let expected = memo_identity_record_path(map.root_id(), map.path())?;
    let expected_name = Path::new(expected.as_str())
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("");
    if stem != expected_name {
        return Err(corruption(
            "legacy_identity_path_mismatch",
            "legacy identity record hash does not match its filename",
        ));
    }
    Ok(())
}

fn validate_legacy_purge_stem(record: &PurgeRecordV1, stem: &str) -> Result<(), LomoError> {
    let expected = purge_record_relative_path(&record.memo_id)?;
    let expected_stem = Path::new(expected.as_str())
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("");
    if stem != expected_stem {
        return Err(corruption(
            "legacy_purge_path_mismatch",
            "legacy purge record stem does not match memo identity hash",
        ));
    }
    Ok(())
}

fn upsert_memo_state_legacy_tx(
    tx: &Transaction<'_>,
    state: &ControlMemoState,
) -> Result<(), LomoError> {
    let gen_i64 = i64::try_from(state.generation)
        .map_err(|_error| validation("state_generation_overflow", "generation exceeds sqlite"))?;
    let _rows = tx
        .execute(
            "INSERT INTO memo_state(
                 memo_id, is_pinned, pinned_at_ms, trashed_at_ms, generation,
                 updated_at_ms, pin_operation_id, trash_operation_id, head_revision_id
             )
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(memo_id) DO UPDATE SET
                 is_pinned = excluded.is_pinned,
                 pinned_at_ms = excluded.pinned_at_ms,
                 trashed_at_ms = excluded.trashed_at_ms,
                 generation = excluded.generation,
                 updated_at_ms = excluded.updated_at_ms,
                 pin_operation_id = excluded.pin_operation_id,
                 trash_operation_id = excluded.trash_operation_id,
                 head_revision_id = excluded.head_revision_id
             WHERE excluded.generation > memo_state.generation",
            params![
                state.memo_id,
                i64::from(state.is_pinned),
                state.pinned_at_ms,
                state.trashed_at_ms,
                gen_i64,
                state.updated_at_ms,
                state.pin_operation_id,
                state.trash_operation_id,
                state.head_revision_id,
            ],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn import_legacy_identities(
    conn: &mut Connection,
    source: &dyn LegacyRecordSource,
    identity_dir: &Path,
    batch_size: usize,
    stop: &AtomicBool,
) -> Result<(usize, bool), LomoError> {
    let mut count = 0_usize;
    let finished = for_each_dir_batch(source, identity_dir, batch_size, stop, |chunk| {
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        for (path, stem) in chunk {
            let bytes = source.read(path)?;
            let map = MemoIdentityMap::decode(&bytes)?;
            validate_legacy_identity_stem(&map, stem)?;
            if !has_identity_doc_tx(&tx, map.path().as_str())? {
                upsert_identity_map_tx(&tx, &map, 0)?;
                count = count.saturating_add(1);
            }
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    })?;
    Ok((count, finished))
}

fn import_legacy_purges(
    conn: &mut Connection,
    source: &dyn LegacyRecordSource,
    purged_dir: &Path,
    batch_size: usize,
    stop: &AtomicBool,
) -> Result<(usize, bool), LomoError> {
    let mut count = 0_usize;
    let finished = for_each_dir_batch(source, purged_dir, batch_size, stop, |chunk| {
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        for (path, stem) in chunk {
            let bytes = source.read(path)?;
            let record: PurgeRecordV1 = decode_purge_record(&bytes)?;
            validate_legacy_purge_stem(&record, stem)?;
            let changed = tx
                .execute(
                    "INSERT OR IGNORE INTO purged_memo(memo_id, purged_at_ms, reason)
                     VALUES(?1, ?2, ?3)",
                    params![record.memo_id, record.purged_at_ms, record.operation_id],
                )
                .map_err(|error| from_sqlite(&error))?;
            if changed > 0 {
                count = count.saturating_add(1);
            }
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    })?;
    Ok((count, finished))
}

fn decode_legacy_state_entry(
    source: &dyn LegacyRecordSource,
    head_path: &Path,
    stem: &str,
    objects_dir: &Path,
) -> Result<ControlMemoState, LomoError> {
    let head_record = decode_record(&source.read(head_path)?)?;
    if head_record.payload.kind != LomoRecordKind::State {
        return Err(corruption(
            "legacy_state_head_kind",
            "state head record has wrong kind",
        ));
    }
    let head: StateHead = serde_json::from_str(&head_record.payload.body_json)
        .map_err(|error| corruption("legacy_state_head_json", &error.to_string()))?;
    if head.memo_id != stem || head_record.payload.record_id != format!("head:{stem}") {
        return Err(corruption(
            "legacy_state_head_mismatch",
            "state head does not match its filename stem",
        ));
    }
    let obj_path = objects_dir.join(format!("{}.rec", head.head_revision_id.as_str()));
    let obj_record = decode_record(&source.read(&obj_path)?)?;
    if obj_record.payload.kind != LomoRecordKind::State
        || obj_record.payload.record_id != head.head_revision_id.as_str()
    {
        return Err(corruption(
            "legacy_state_object_kind",
            "state object envelope does not match head claim",
        ));
    }
    let revision: StateRevisionV2 = serde_json::from_str(&obj_record.payload.body_json)
        .map_err(|error| corruption("legacy_state_object_json", &error.to_string()))?;
    let expected_rev = &head.head_revision_id;
    if revision.memo_id != head.memo_id || revision.revision_id != *expected_rev {
        return Err(corruption(
            "legacy_state_object_invalid",
            "state revision identity mismatches head pointer",
        ));
    }
    if revision.recomputed_id() != revision.revision_id
        || revision.generation == 0
        || revision.parent_ids.len() > 1
    {
        return Err(corruption(
            "legacy_state_object_invalid",
            "state revision failed content-addressed verification",
        ));
    }
    Ok(ControlMemoState {
        memo_id: revision.memo_id,
        is_pinned: revision.pinned,
        pinned_at_ms: revision.pinned_at_ms,
        trashed_at_ms: revision.trashed_at_ms,
        generation: revision.generation,
        updated_at_ms: revision.created_at_ms,
        pin_operation_id: revision.pin_operation_id,
        trash_operation_id: revision.trash_operation_id,
        head_revision_id: revision.revision_id.as_str().to_owned(),
    })
}

fn import_legacy_states(
    conn: &mut Connection,
    source: &dyn LegacyRecordSource,
    state_dir: &Path,
    batch_size: usize,
    stop: &AtomicBool,
) -> Result<(usize, bool), LomoError> {
    let heads_dir = state_dir.join("heads");
    let objects_dir = state_dir.join("objects");
    if !source.exists(&heads_dir)? {
        return Ok((0, true));
    }
    let mut count = 0_usize;
    let finished = for_each_dir_batch(source, &heads_dir, batch_size, stop, |chunk| {
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        for (path, stem) in chunk {
            let state = decode_legacy_state_entry(source, path, stem, &objects_dir)?;
            upsert_memo_state_legacy_tx(&tx, &state)?;
            count = count.saturating_add(1);
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    })?;
    Ok((count, finished))
}

fn import_single_legacy_history_head_tx(
    tx: &Transaction<'_>,
    source: &dyn LegacyRecordSource,
    head_path: &Path,
    stem: &str,
    objects_dir: &Path,
    source_path_override: &str,
) -> Result<usize, LomoError> {
    let head_rec = decode_record(&source.read(head_path)?)?;
    if head_rec.payload.kind != LomoRecordKind::History
        || head_rec.payload.record_id != format!("head:{stem}")
    {
        return Err(corruption(
            "legacy_history_head_invalid",
            "legacy history head has wrong kind or envelope id",
        ));
    }
    let head: HistoryHead = serde_json::from_str(&head_rec.payload.body_json)
        .map_err(|error| corruption("legacy_history_head_json", &error.to_string()))?;
    if head.memo_id != stem {
        return Err(corruption(
            "legacy_history_head_mismatch",
            "legacy history head memo_id mismatches stem",
        ));
    }
    if has_history_memo_tx(tx, &head.memo_id)? {
        return Ok(0);
    }
    let resolved_source = if source_path_override.is_empty() {
        lookup_identity_source_path_tx(tx, &head.memo_id)?.unwrap_or_else(String::new)
    } else {
        source_path_override.to_owned()
    };
    let chain = load_legacy_memo_chain(source, objects_dir, &head, &resolved_source)?;
    let mut min_next_seq = current_max_history_seq_tx(tx, &head.memo_id)?.saturating_add(1);
    let mut rev_count = 0_usize;
    for item in chain {
        let target_seq = min_next_seq.max(item.revision.generation);
        min_next_seq = target_seq.saturating_add(1);
        let parent_id = item
            .revision
            .parent_ids
            .first()
            .map(|p| p.as_str().to_owned());
        let input = AppendHistoryInput {
            memo_id: &item.revision.memo_id,
            revision_seq: Some(target_seq),
            revision_id: Some(item.revision.revision_id.as_str()),
            parent_id: parent_id.as_deref(),
            created_at_ms: item.revision.created_at_ms,
            updated_at_ms: item.revision.created_at_ms,
            source_path: &item.source_path,
            content: &item.revision.content,
            content_fingerprint: &item.revision.content_digest,
            pruned_at_ms: item.revision.created_at_ms.max(1),
        };
        let _inserted = append_history_revision_tx(tx, &input)?;
        rev_count = rev_count.saturating_add(1);
    }
    Ok(rev_count)
}

fn import_legacy_history(
    conn: &mut Connection,
    source: &dyn LegacyRecordSource,
    history_dir: &Path,
    batch_size: usize,
    stop: &AtomicBool,
) -> Result<(usize, usize, bool), LomoError> {
    let tombstones_dir = history_dir.join("tombstones");
    let heads_dir = history_dir.join("heads");
    let objects_dir = history_dir.join("objects");

    let mut tombstones_count = 0_usize;
    if source.exists(&tombstones_dir)? {
        let (count, finished) =
            import_legacy_history_tombstones(conn, source, &tombstones_dir, batch_size, stop)?;
        tombstones_count = count;
        if !finished {
            return Ok((0, tombstones_count, false));
        }
    }
    if !source.exists(&heads_dir)? {
        return Ok((0, tombstones_count, true));
    }
    let mut rev_count = 0_usize;
    let finished = for_each_dir_batch(source, &heads_dir, batch_size, stop, |chunk| {
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        for (head_path, stem) in chunk {
            rev_count = rev_count.saturating_add(import_single_legacy_history_head_tx(
                &tx,
                source,
                head_path,
                stem,
                &objects_dir,
                "",
            )?);
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    })?;
    Ok((rev_count, tombstones_count, finished))
}

fn import_legacy_history_tombstones(
    conn: &mut Connection,
    source: &dyn LegacyRecordSource,
    tombstones_dir: &Path,
    batch_size: usize,
    stop: &AtomicBool,
) -> Result<(usize, bool), LomoError> {
    let mut count = 0_usize;
    let finished = for_each_dir_batch(source, tombstones_dir, batch_size, stop, |chunk| {
        let tx = conn
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|error| from_sqlite(&error))?;
        for (path, stem) in chunk {
            let record = decode_record(&source.read(path)?)?;
            if record.payload.kind != LomoRecordKind::HistoryTombstone
                || record.payload.record_id != stem.as_str()
            {
                return Err(corruption(
                    "legacy_history_tombstone_invalid",
                    "history tombstone envelope mismatches kind or stem",
                ));
            }
            let tombstone: HistoryTombstone = serde_json::from_str(&record.payload.body_json)
                .map_err(|error| corruption("legacy_history_tombstone_json", &error.to_string()))?;
            if tombstone.revision_id.as_str() != stem {
                return Err(corruption(
                    "legacy_history_tombstone_mismatch",
                    "history tombstone body disagrees with filename",
                ));
            }
            let _rows = tx
                .execute(
                    "INSERT OR IGNORE INTO memo_history_tombstone(revision_id, memo_id, pruned_at_ms)
                     VALUES(?1, ?2, ?3)",
                    params![
                        tombstone.revision_id.as_str(),
                        tombstone.memo_id,
                        tombstone.pruned_at_ms,
                    ],
                )
                .map_err(|error| from_sqlite(&error))?;
            count = count.saturating_add(1);
        }
        tx.commit().map_err(|error| from_sqlite(&error))
    })?;
    Ok((count, finished))
}

#[derive(Clone, Eq, PartialEq)]
struct HistoryFrontierItem {
    max_generation: u64,
    revision_id: RevisionId,
}

impl Ord for HistoryFrontierItem {
    fn cmp(&self, other: &Self) -> CmpOrdering {
        self.max_generation
            .cmp(&other.max_generation)
            .then_with(|| other.revision_id.as_str().cmp(self.revision_id.as_str()))
    }
}

impl PartialOrd for HistoryFrontierItem {
    fn partial_cmp(&self, other: &Self) -> Option<CmpOrdering> {
        Some(self.cmp(other))
    }
}

fn decode_validated_legacy_history_object(
    source: &dyn LegacyRecordSource,
    objects_dir: &Path,
    memo_id: &str,
    rev_id: &RevisionId,
) -> Result<HistoryRevisionV2, LomoError> {
    let obj_path = objects_dir.join(format!("{}.rec", rev_id.as_str()));
    let rec = decode_record(&source.read(&obj_path)?)?;
    if rec.payload.kind != LomoRecordKind::History || rec.payload.record_id != rev_id.as_str() {
        return Err(corruption(
            "legacy_history_object_kind",
            "history object envelope mismatches id or kind",
        ));
    }
    let rev: HistoryRevisionV2 = serde_json::from_str(&rec.payload.body_json)
        .map_err(|error| corruption("legacy_history_object_json", &error.to_string()))?;
    let digest = SourceFingerprint::of_bytes(rev.content.as_bytes());
    let expected_id = RevisionId::compute(
        &rev.memo_id,
        &rev.parent_ids,
        &rev.content_digest,
        &rev.canonical_metadata,
    );
    if rev.memo_id != memo_id
        || rev.revision_id != *rev_id
        || digest.as_str() != rev.content_digest
        || expected_id != rev.revision_id
        || rev.generation == 0
        || rev.parent_ids.len() > 2
        || (rev.parent_ids.is_empty() && rev.generation != 1)
    {
        return Err(corruption(
            "legacy_history_object_invalid",
            "legacy history object failed content-addressed verification",
        ));
    }
    Ok(rev)
}

fn min_kept_generation(kept: &[HistoryRevisionV2]) -> Option<u64> {
    if kept.len() < MAX_HISTORY_REVISIONS_PER_MEMO {
        None
    } else {
        kept.last().map(|row| row.generation)
    }
}

fn push_bounded_history_parents(
    source: &dyn LegacyRecordSource,
    objects_dir: &Path,
    rev: &HistoryRevisionV2,
    visited: &HashSet<RevisionId>,
    min_kept_gen: Option<u64>,
    frontier: &mut BinaryHeap<HistoryFrontierItem>,
) -> Result<(), LomoError> {
    let parent_upper = rev.generation.saturating_sub(1);
    if min_kept_gen.is_some_and(|min_gen| parent_upper < min_gen) {
        return Ok(());
    }
    for parent in &rev.parent_ids {
        if !visited.contains(parent)
            && source.exists(&objects_dir.join(format!("{}.rec", parent.as_str())))?
        {
            frontier.push(HistoryFrontierItem {
                max_generation: parent_upper,
                revision_id: parent.clone(),
            });
        }
    }
    Ok(())
}

fn load_legacy_memo_chain(
    source: &dyn LegacyRecordSource,
    objects_dir: &Path,
    head: &HistoryHead,
    source_path: &str,
) -> Result<Vec<LegacyHistoryItem>, LomoError> {
    MemoId::parse(&head.memo_id)?;
    let mut visited = HashSet::new();
    let mut kept: Vec<HistoryRevisionV2> = Vec::with_capacity(MAX_HISTORY_REVISIONS_PER_MEMO + 1);
    let mut frontier = BinaryHeap::new();

    let head_rev = decode_validated_legacy_history_object(
        source,
        objects_dir,
        &head.memo_id,
        &head.head_revision_id,
    )?;
    visited.insert(head.head_revision_id.clone());
    kept.push(head_rev.clone());
    push_bounded_history_parents(
        source,
        objects_dir,
        &head_rev,
        &visited,
        None,
        &mut frontier,
    )?;

    while let Some(next) = frontier.pop() {
        if min_kept_generation(&kept).is_some_and(|min_gen| next.max_generation < min_gen) {
            break;
        }
        if !visited.insert(next.revision_id.clone()) {
            continue;
        }
        let rev = decode_validated_legacy_history_object(
            source,
            objects_dir,
            &head.memo_id,
            &next.revision_id,
        )?;
        kept.push(rev.clone());
        kept.sort_by(|a, b| {
            b.generation
                .cmp(&a.generation)
                .then_with(|| a.revision_id.cmp(&b.revision_id))
        });
        kept.truncate(MAX_HISTORY_REVISIONS_PER_MEMO);
        let cutoff = min_kept_generation(&kept);
        push_bounded_history_parents(source, objects_dir, &rev, &visited, cutoff, &mut frontier)?;
    }

    kept.sort_by(|a, b| {
        a.generation
            .cmp(&b.generation)
            .then_with(|| a.revision_id.cmp(&b.revision_id))
    });
    Ok(kept
        .into_iter()
        .map(|revision| LegacyHistoryItem {
            revision,
            source_path: source_path.to_owned(),
        })
        .collect())
}

fn mark_legacy_import_done(conn: &Connection, key: &str) -> Result<(), LomoError> {
    conn.execute(
        "INSERT INTO control_meta(key, value) VALUES(?1, '1')
             ON CONFLICT(key) DO UPDATE SET value = '1'",
        params![key],
    )
    .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn cleanup_legacy_subtrees(lomo_root: &Path, subtrees: &[PathBuf]) -> Result<(), LomoError> {
    for subtree in subtrees {
        if subtree.exists() {
            fs::remove_dir_all(subtree).map_err(|error| {
                storage(
                    "legacy_cleanup_failed",
                    &format!(
                        "cannot remove imported subtree {}: {error}",
                        subtree.display()
                    ),
                )
            })?;
        }
        if let Some(parent) = subtree.parent()
            && parent != lomo_root
            && parent.exists()
            && fs::read_dir(parent)
                .map_err(|error| storage("legacy_cleanup_failed", &error.to_string()))?
                .next()
                .is_none()
        {
            fs::remove_dir(parent).map_err(|error| {
                storage(
                    "legacy_cleanup_failed",
                    &format!("cannot remove empty dir {}: {error}", parent.display()),
                )
            })?;
        }
    }
    Ok(())
}
