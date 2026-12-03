//! Local data-loop owner for stage-3 dark-build (`lomo-store`).
//!
//! Owns `SQLite` query projections, Tantivy + Charabia search projections, memo transaction recovery,
//! `.lomo/` durable format, rebuild (packages P3-01..P3-06), reminder business state (P3-07),
//! and archive v2 orchestration (stage-4 P4-06..P4-08).
//!
//! Production dual-stack with Room is forbidden; dark-build until atomic cutover (P3-10).

#![deny(unsafe_code)]

mod archive;
mod content_db;
mod content_facts;
mod control_db;
mod cursor;
mod error;
mod history_refs;
mod layout_plan;
mod listing_watermark;
mod lomo_format;
mod media_index;
mod open;
mod publication;
mod purge;
mod query;
mod reader;
mod rebuild;
mod reminder;
mod saf_doc_cache;
mod schema;
pub mod search;
mod statistics_projection;
mod sync_db;
mod sync_file_cache;
mod sync_local;
mod thumbnail_cache;
mod transaction;

pub use archive::{
    ARCHIVE_MANIFEST_ENTRY, ARCHIVE_MANIFEST_SCHEMA_V2, ArchiveEntryKind, ArchiveInspectResult,
    ArchiveManifestEntry, ArchiveManifestV2, MAX_COMPRESSION_RATIO, MAX_ENTRY_UNCOMPRESSED_BYTES,
    archive_activate, archive_activate_with_rename, archive_import, archive_inspect,
};
pub use content_facts::{
    BODY_PREVIEW_MAX_CHARS, ContentFacts, ProjectionDigest, aggregate_memo_digest, body_preview,
    count_characters, count_words, fingerprint_content, merge_tags, project_content_facts,
    project_reminder_references,
};
pub use control_db::{
    AppendHistoryInput, CONTROL_DB_FILE_NAME, CONTROL_SCHEMA_VERSION, ControlHistoryEntry,
    ControlMemoState, ControlStateChange, ControlStore, KEYFRAME_INTERVAL, LegacyImportSummary,
    LegacyRecordSource, MAX_HISTORY_REVISIONS_PER_MEMO, WorkspaceLayoutMigrationAction,
    WorkspaceLayoutMigrationFile,
};
// Attachment-destination canonicalization is owned by `lomo_workspace`; re-export the authority
// so projection callers share one implementation.
pub use cursor::{HistoryPageCursor, PageCursor, PagePosition, fingerprint_query};
pub use history_refs::{
    DEFAULT_HISTORY_MEDIA_RETENTION_REVISIONS, HistoryAttachmentRef, HistoryRevisionBody,
    MemoHistoryPage, MemoHistoryRevision, list_history_attachment_refs,
    list_history_revision_bodies, list_memo_history,
};
pub use layout_plan::WorkspaceLayoutPlan;
pub use listing_watermark::directory_listing_digest;
pub use lomo_format::{
    BatchDeleteReminderSet, BatchDeleteTarget, LOMO_CODEC_SCHEMA, LOMO_MAGIC, LomoLayoutVersion,
    LomoPayload, LomoRecord, LomoRecordKind, MemoCommandKind, OperationIntent, OperationStatus,
    WorkspaceLayout, decode_record, encode_record, isolate_corrupt_record, read_record,
    write_record_atomic,
};
pub use lomo_workspace::{
    canonical_attachment_keys, canonical_attachment_path, is_external_attachment_destination,
};
pub use open::{
    OpenIntegrityMode, OpenedStore, SQLITE_DIR_NAME, SQLITE_FILE_NAME, database_path, open_store,
    open_store_with_integrity,
};
pub use publication::{DocumentPublication, ProjectionClock, RebuiltPublicationEvidence};
pub use purge::{
    PURGE_RECORD_DIRECTORY, PurgeRecordV1, decode_purge_record, encode_purge_record,
    list_purged_memo_ids, purge_record_relative_path, read_purge_record, write_purge_record_atomic,
};
pub use query::{
    AttachmentBrowserPage, AttachmentBrowserRow, GalleryImageGeometry, GalleryPage, GalleryRow,
    MemoCursorWindow, MemoFilters, MemoPage, MemoPreviewSource, MemoQuery, MemoQueryBoundary,
    MemoQueryStart, MemoReminderProjection, MemoSnapshot, MemoSort, MemoSortField,
    MemoStatisticsRow, MemoSummary, MemoWindowSides, ProjectedAttachmentRef,
    SIDEBAR_PROJECTION_SCHEMA, SidebarDateCount, SidebarProjection, SidebarTagCount, SortDirection,
    StoreStats, TagSelectionMode, active_memo_ids_for_source_path, get_memo,
    get_memo_preview_sources, get_memo_projection, get_projected_memo, get_projected_memos,
    history_record_owner, list_projected_attachment_refs, memo_ids_for_source_path,
    memo_source_path, memos_matching_window, pinned_memo_timestamps, purged_memo_ids, query_count,
    query_gallery_page, query_memo_statistics_rows, query_memos, query_memos_starting_at,
    query_memos_with_boundary, query_reminder_projections, query_sidebar_projection, query_stats,
    source_document_fingerprint, trashed_memo_ids,
};
pub use reader::StoreReader;
use std::collections::{BTreeMap, BTreeSet};
mod reader_pool;
pub use reader_pool::{ReaderPoolOptions, StoreReaderLease, StoreReaderPool};
pub use rebuild::{
    RebuildCheckpoint, RebuildPhase, RebuildResult, SafMemoCreateBegin, SafMemoCreateBeginResult,
    SafMemoPublication, SafPermanentDeleteMemoResult, SafPermanentDeleteTarget,
    SafProjectionCommitResult, SafProjectionMutation, SafProjectionMutationKind,
    SafProjectionRebuild, ScannedHistoryProjection, ScannedIncrementalFacts, ScannedListingRow,
    ScannedMemoHistoryReplace, ScannedMemoProjection, ScannedPinProjection, ScannedRowImage,
    ScannedTrashProjection, WorkspaceListingDelta, ensure_writable, rebuild_scanned_projection,
    run_rebuild, write_gate_for_checkpoint,
};
pub use reminder::{
    PlannedAlarm, REMINDER_ROLLING_WINDOW, ReminderCommand, ReminderCommandResult, ReminderPlan,
    ReminderQuery, ReminderSessionInput, SnoozeStore, apply_reminder_command, query_reminder_plan,
    resolve_floating_local_to_utc_ms, session_base_trigger_utc_ms,
};
pub use saf_doc_cache::{
    SafDocCacheEntry, SafDocCacheStore, clear_saf_doc_cache_for_tree, delete_saf_doc_cache_entry,
    delete_saf_doc_cache_subtree, get_saf_doc_cache, get_saf_doc_cache_by_rel_path,
    list_saf_doc_cache_children, upsert_saf_doc_cache_batch,
};
pub use schema::{BUSY_TIMEOUT_MS, STORE_SCHEMA_VERSION, TOKENIZER_VERSION, tables};
pub use search::{
    AnalyzedToken, MAX_PINYIN_QUERY_LEN, MAX_SEARCH_QUERY_BYTES, SearchChunkPlan,
    SearchCoordinator, SearchIndexStats, SearchPageRequest, SearchQueryPlan, SearchSpanPlan,
    StoreSearchMode, analyze_charabia_tokens, analyze_cjk_bigrams, extract_pinyin_full_tokens,
    extract_pinyin_initial_tokens, fuzzy_edit_distance, is_cjk, is_emoji_char,
    is_pinyin_query_token, normalize_cjk_char, source_path_raw_spans, tokenizer_version,
};
pub use statistics_projection::StatisticsBucket;
pub use sync_db::{
    SYNC_DB_FILE_NAME, SyncBaselineRecord, SyncListingPages, SyncLocalInventory,
    SyncPartitionState, SyncRemoteSeenSession, SyncScopeIngest, SyncScopeInventory, SyncScopedFact,
    SyncScopedPath, SyncStateStore, SyncTombstoneRecord,
};
pub use sync_local::{
    LocalSyncCommitResult, LocalSyncMutation, LocalSyncMutationBatch, LocalSyncMutationResult,
    PreparedSyncApply, SafProjectionBinding, SyncLocalPathFact, SyncLocalSnapshot,
    SyncPlatformAction, SyncPlatformActionResult, apply_local_sync_batch_direct, commit_sync_apply,
    memo_content_revision, prepare_sync_apply, snapshot_sync_view, sync_local_write_authority,
    verify_platform_results,
};
pub use transaction::{
    CrashPoint, MemoCommand, MemoCommitResult, WriteGate, apply_memo_command,
    cleanup_expired_operations, create_received_memo, refuse_v1_writers_on_layout_v2,
    select_pending_promotes,
};

use std::sync::Arc;

use crate::rebuild::{
    begin_saf_memo_create_on_connection, commit_saf_projection_mutation_on_connection,
    rollback_saf_memo_create_on_connection,
};

use std::path::{Path, PathBuf};

use rusqlite::{Error as SqliteError, params};

use lomo_core::{ErrorCategory, LomoError, PageSize, RelativeWorkspacePath, RetryDisposition};

use crate::error::from_sqlite;

/// Open local store handle for a workspace root.
pub struct Store {
    workspace_root: PathBuf,
    opened: OpenedStore,
    high_water_revision: u64,
    event_sequence: u64,
    search: Arc<SearchCoordinator>,
    thumbnail_cache: Option<thumbnail_cache::ThumbnailCache>,
}

/// Committed operation records are replay guards, not an unbounded event log.
///
/// Retain them long enough to cover normal retry/restart windows, then remove them at the next
/// store-open boundary. Incomplete records are deliberately left untouched for recovery and
/// diagnostics.
pub const OPERATION_LOG_RETENTION_MS: u64 = 30 * 24 * 60 * 60 * 1_000;

impl Store {
    /// Opens (or creates) the store for `workspace_root`.
    ///
    /// # Errors
    ///
    /// Propagates open/schema/integrity failures from [`open_store`].
    /// Fails closed with `layout_v2_requires_v2_writers` when the workspace layout head is already
    /// V2 while this crate still only writes v1-shaped history/state (dual-layout fence until
    /// store v2 writers cut over).
    pub fn open(workspace_root: impl AsRef<Path>) -> Result<Self, LomoError> {
        let workspace_root = workspace_root.as_ref().to_path_buf();
        // Dual-layout fence at the store open boundary (generation fence + layout authority).
        let paths = WorkspaceLayout::for_workspace(&workspace_root);
        refuse_v1_writers_on_layout_v2(&paths)?;
        let opened = open_store(&workspace_root)?;
        // Lifecycle wiring for the transaction journal: successful replay guards are bounded at
        // one explicit engine-open boundary, while non-committed intents remain recoverable.
        cleanup_expired_operations(&workspace_root, OPERATION_LOG_RETENTION_MS)?;
        let high_water_revision = read_meta_u64(&opened.connection, "high_water_revision")?;
        let event_sequence = read_meta_u64(&opened.connection, "event_sequence")?;
        let search = SearchCoordinator::for_root(&workspace_root);
        Ok(Self {
            workspace_root,
            opened,
            high_water_revision,
            event_sequence,
            search,
            thumbnail_cache: None,
        })
    }

    /// Opens an app-private query projection without creating workspace durable facts.
    ///
    /// SAF user bytes and `.lomo` authority remain behind platform actions; this handle can query
    /// only the rebuildable `SQLite` projection published by [`rebuild_scanned_projection`].
    ///
    /// # Errors
    ///
    /// Propagates open/schema/integrity failures from [`open_store`].
    pub fn open_projection(projection_root: impl AsRef<Path>) -> Result<Self, LomoError> {
        let workspace_root = projection_root.as_ref().to_path_buf();
        let opened = open_store(&workspace_root)?;
        // A SAF projection is still an engine-owned operation boundary.  Its durable operation
        // directory is normally empty (provider jobs keep their replay ledger in the projection
        // root), but when it is present it must obey exactly the same bounded committed-record
        // policy as a Direct workspace.  Leaving this lifecycle step to `Store::open` would make
        // replay-guard retention depend on the storage driver and let one mode grow without
        // bound.
        cleanup_expired_operations(&workspace_root, OPERATION_LOG_RETENTION_MS)?;
        let high_water_revision = read_meta_u64(&opened.connection, "high_water_revision")?;
        let event_sequence = read_meta_u64(&opened.connection, "event_sequence")?;
        let search = SearchCoordinator::for_root(&workspace_root);
        Ok(Self {
            workspace_root,
            opened,
            high_water_revision,
            event_sequence,
            search,
            thumbnail_cache: None,
        })
    }

    /// Workspace root this store is bound to.
    #[must_use]
    pub fn workspace_root(&self) -> &Path {
        &self.workspace_root
    }

    /// Observed open diagnostics.
    #[must_use]
    pub fn open_info(&self) -> OpenInfo {
        OpenInfo {
            foreign_keys: self.opened.foreign_keys,
            journal_mode: self.opened.journal_mode.clone(),
            user_version: self.opened.user_version,
            busy_timeout_ms: self.opened.busy_timeout_ms,
            integrity_ok: self.opened.integrity_ok,
            full_integrity_checked: self.opened.full_integrity_checked,
            database_path: self.opened.database_path.clone(),
        }
    }

    /// Runs an explicit full-database `PRAGMA quick_check` on demand.
    ///
    /// # Errors
    ///
    /// Returns `sqlite_integrity_failed` or SQLite storage errors when the database fails checks.
    pub fn verify_integrity(&self) -> Result<(), LomoError> {
        if !open::quick_integrity(&self.opened.connection)? {
            return Err(error::corruption(
                "sqlite_integrity_failed",
                "PRAGMA quick_check did not return ok",
            ));
        }
        Ok(())
    }

    /// Reads the last completed background integrity check of this projection.
    /// # Errors
    /// Returns a storage error or rejects malformed metadata.
    pub fn last_integrity_check_ms(&self) -> Result<u64, LomoError> {
        read_meta_u64_optional(&self.opened.connection, "last_integrity_check_ms")
    }

    /// Records a successful check of the same publication.
    /// # Errors
    /// Returns SQLite write failures.
    pub fn record_integrity_check(&self, revision: u64, now_ms: u64) -> Result<bool, LomoError> {
        if revision != self.high_water_revision() {
            return Ok(false);
        }
        write_meta_u64(&self.opened.connection, "last_integrity_check_ms", now_ms)?;
        Ok(true)
    }

    /// Current high-water core revision counter.
    #[must_use]
    pub const fn high_water_revision(&self) -> u64 {
        self.high_water_revision
    }

    /// Current event sequence counter.
    #[must_use]
    pub const fn event_sequence(&self) -> u64 {
        self.event_sequence
    }

    #[must_use]
    pub const fn projection_clock(&self) -> ProjectionClock {
        ProjectionClock {
            core_revision: self.high_water_revision,
            event_sequence: self.event_sequence,
        }
    }

    /// Content listing digest persisted after the last successful mount reconcile.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn workspace_listing_digest(&self) -> Result<Option<String>, LomoError> {
        read_meta_optional(&self.opened.connection, "workspace_listing_digest")
    }

    /// Reads the host identity of the last verified workspace presentation.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn presentation_workspace(&self) -> Result<Option<String>, LomoError> {
        read_meta_optional(&self.opened.connection, "presentation_workspace")
    }

    /// Clears the presentation binding before opening a different workspace.
    ///
    /// # Errors
    /// Propagates SQLite write failures.
    pub fn clear_presentation_workspace(&self) -> Result<(), LomoError> {
        self.opened
            .connection
            .execute(
                "DELETE FROM store_meta WHERE key = 'presentation_workspace'",
                [],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Binds a verified projection to its host workspace identity.
    ///
    /// # Errors
    /// Propagates SQLite write failures.
    pub fn bind_presentation_workspace(&self, identity: &str) -> Result<(), LomoError> {
        self.opened
            .connection
            .execute(
                "INSERT INTO store_meta(key, value) VALUES('presentation_workspace', ?1)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value
                 WHERE value != excluded.value",
                rusqlite::params![identity],
            )
            .map_err(|error| from_sqlite(&error))?;
        Ok(())
    }

    /// Compares a complete, path-ordered observation with the committed listing.
    ///
    /// # Errors
    /// Returns SQLite failures or rejects out-of-order or duplicate paths.
    pub fn diff_workspace_listing<'a>(
        &self,
        current: impl IntoIterator<Item = (&'a str, &'a str)>,
    ) -> Result<WorkspaceListingDelta, LomoError> {
        rebuild::diff_workspace_listing(&self.opened.connection, current)
    }

    /// Whether the committed listing contains each observed path and no portable trash records.
    /// # Errors
    /// Propagates errors reading the committed listing index.
    pub fn can_reconcile_observed_journals(
        &self,
        paths: &[RelativeWorkspacePath],
    ) -> Result<bool, LomoError> {
        let connection = &self.opened.connection;
        let trash: bool = connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM file_listing WHERE path >= '.trash/' AND path < '.trash0')",
            [],
            |row| row.get(0),
        ).map_err(|error| from_sqlite(&error))?;
        if trash {
            return Ok(false);
        }
        let mut query = connection
            .prepare("SELECT EXISTS(SELECT 1 FROM file_listing WHERE path = ?1)")
            .map_err(|error| from_sqlite(&error))?;
        for path in paths {
            let present: bool = query
                .query_row([path.as_str()], |row| row.get(0))
                .map_err(|error| from_sqlite(&error))?;
            if !present {
                return Ok(false);
            }
        }
        Ok(true)
    }

    /// Accumulates reconcile telemetry counters in `store_meta`.
    ///
    /// `fell_back` bumps `reconcile_fallback_total` — a reconcile pass that had to
    /// re-materialize the whole projection because cheaper evidence could not prove scope.
    /// `skipped_sync_subtrees` adds to `reconcile_skipped_sync_v1_total` — `.lomo/sync`
    /// subtrees the enumeration excluded from the admitted listing. Callers persist
    /// counters only on reconciles that committed writes, so a digest-matched no-op
    /// reconcile never pays a write for telemetry.
    ///
    /// # Errors
    /// Propagates SQLite read/write failures; the two counters commit atomically.
    pub fn record_reconcile_telemetry(
        &mut self,
        fell_back: bool,
        skipped_sync_subtrees: u64,
    ) -> Result<(), LomoError> {
        let transaction = self
            .opened
            .connection
            .unchecked_transaction()
            .map_err(|error| from_sqlite(&error))?;
        if fell_back {
            increment_meta_u64(&transaction, "reconcile_fallback_total", 1)?;
        }
        if skipped_sync_subtrees > 0 {
            increment_meta_u64(
                &transaction,
                "reconcile_skipped_sync_v1_total",
                skipped_sync_subtrees,
            )?;
        }
        transaction.commit().map_err(|error| from_sqlite(&error))
    }

    /// Reconcile telemetry counters `(fallback_total, skipped_sync_v1_total)`.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn reconcile_telemetry(&self) -> Result<(u64, u64), LomoError> {
        Ok((
            read_meta_u64_optional(&self.opened.connection, "reconcile_fallback_total")?,
            read_meta_u64_optional(&self.opened.connection, "reconcile_skipped_sync_v1_total")?,
        ))
    }

    /// Every `file_fingerprint` a committed `memo` row still projects — the fingerprints a
    /// future edit may cite as its baseline. Trashed identities carry their fingerprint on
    /// the same `memo` row (`memo_trash` is a lifecycle side table with no fingerprint
    /// column), so one table covers both lanes.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn live_document_fingerprints(&self) -> Result<BTreeSet<String>, LomoError> {
        let mut out = BTreeSet::new();
        let mut statement = self
            .opened
            .connection
            .prepare("SELECT file_fingerprint FROM memo")
            .map_err(|error| from_sqlite(&error))?;
        let rows = statement
            .query_map([], |row| row.get::<_, String>(0))
            .map_err(|error| from_sqlite(&error))?;
        for row in rows {
            out.insert(row.map_err(|error| from_sqlite(&error))?);
        }
        Ok(out)
    }

    /// Applies path-scoped scanned facts to the live projection in one transaction.
    ///
    /// The application layer supplies only facts whose provenance is proven scoped to changed
    /// workspace paths; the commit recomputes derived aggregates and the listing digest so the
    /// result is indistinguishable from a fresh materialize of the same durable facts.
    /// `RebuildResult::rewritten` reports whether the apply moved projection content —
    /// a content-identical fact set reports `false` and leaves the high-water clock alone.
    /// A moved apply commits a new publication clock; the cached counters re-anchor to it so
    /// `high_water_revision` in the result and every later read reflect the committed metas.
    ///
    /// # Errors
    /// Propagates validation/storage failures; nothing commits on error.
    pub fn apply_scanned_incremental(
        &mut self,
        facts: &ScannedIncrementalFacts,
    ) -> Result<RebuildResult, LomoError> {
        let clock = rebuild::apply_scanned_incremental(&self.opened.connection, facts)?;
        if let Some(clock) = clock {
            self.high_water_revision = clock.core_revision;
            self.event_sequence = clock.event_sequence;
        }
        let mut result = self.reconciled_live_result()?;
        result.rewritten = clock.is_some();
        Ok(result)
    }

    /// Memo owning a durable history record id, when projected.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn history_record_owner(&self, record_id: &str) -> Result<Option<String>, LomoError> {
        history_record_owner(&self.opened.connection, record_id)
    }

    /// Memo identities with a durable trash record row.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn trashed_memo_ids(&self) -> Result<BTreeSet<String>, LomoError> {
        trashed_memo_ids(&self.opened.connection)
    }

    /// Committed `memo_pin` rows keyed by memo identity — the app-private pin facts a
    /// scoped reconcile carries forward for identities durable state never answers for.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn pinned_memo_timestamps(&self) -> Result<BTreeMap<String, i64>, LomoError> {
        pinned_memo_timestamps(&self.opened.connection)
    }

    /// Memo identities with a durable purge tombstone row.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn purged_memo_ids(&self) -> Result<BTreeSet<String>, LomoError> {
        purged_memo_ids(&self.opened.connection)
    }

    /// Source document path recorded for one memo, including trashed rows.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn memo_source_path(&self, memo_id: &str) -> Result<Option<String>, LomoError> {
        memo_source_path(&self.opened.connection, memo_id)
    }

    /// Rebuild result for a live projection that already matches workspace facts.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn reconciled_live_result(&self) -> Result<RebuildResult, LomoError> {
        rebuild::live_reconciled_result(&self.opened.connection, self.high_water_revision)
    }

    /// Whether any projected memo row has an empty `time_part` and requires a workspace rescan.
    ///
    /// # Errors
    /// Propagates SQLite read failures.
    pub fn has_empty_time_part(&self) -> Result<bool, LomoError> {
        rebuild::has_empty_time_part(&self.opened.connection)
    }

    /// Restores the private clock floor before rebuilding a lost query database.
    ///
    /// # Errors
    /// Propagates SQLite or counter decoding errors; counters never move backwards.
    pub fn restore_clock_floor(&mut self, floor: ProjectionClock) -> Result<(), LomoError> {
        let transaction = self
            .opened
            .connection
            .unchecked_transaction()
            .map_err(|error| from_sqlite(&error))?;
        let current = ProjectionClock {
            core_revision: read_meta_u64(&transaction, "high_water_revision")?,
            event_sequence: read_meta_u64(&transaction, "event_sequence")?,
        }
        .max(floor);
        write_meta_u64(&transaction, "high_water_revision", current.core_revision)?;
        write_meta_u64(&transaction, "event_sequence", current.event_sequence)?;
        transaction.commit().map_err(|error| from_sqlite(&error))?;
        self.high_water_revision = current.core_revision;
        self.event_sequence = current.event_sequence;
        Ok(())
    }

    /// Write gate (ready vs rebuild read-only).
    #[must_use]
    pub fn write_gate(&self) -> WriteGate {
        write_gate_for_checkpoint(&self.workspace_root)
    }

    /// Fails closed for Store Direct document commands; replays committed operation ids.
    ///
    /// # Errors
    ///
    /// See [`apply_memo_command`].
    pub fn apply_memo_command(
        &mut self,
        command: &MemoCommand,
        crash_point: Option<CrashPoint>,
    ) -> Result<MemoCommitResult, LomoError> {
        let gate = self.write_gate();
        let result = apply_memo_command(
            &self.workspace_root,
            &self.opened.connection,
            gate,
            command,
            &mut self.high_water_revision,
            &mut self.event_sequence,
            crash_point,
        )?;
        Ok(result)
    }

    /// Allocates and creates one received memo using its original timestamp and next ordinal.
    ///
    /// # Errors
    ///
    /// See [`create_received_memo`].
    pub fn create_received_memo(
        &mut self,
        operation_id: lomo_core::OperationId,
        expected_workspace_generation: &str,
        timestamp_ms: i64,
        content: String,
        pending_promotes: Vec<lomo_media::PromotePlan>,
    ) -> Result<MemoCommitResult, LomoError> {
        let gate = self.write_gate();
        create_received_memo(
            &self.workspace_root,
            &self.opened.connection,
            gate,
            operation_id,
            expected_workspace_generation,
            timestamp_ms,
            content,
            pending_promotes,
            &mut self.high_water_revision,
            &mut self.event_sequence,
        )
    }

    /// Bounded memo query.
    ///
    /// # Errors
    ///
    /// See [`query_memos`].
    pub fn query_memos(
        &self,
        query: &MemoQuery,
        cursor: Option<&PageCursor>,
        page_size: PageSize,
    ) -> Result<MemoPage, LomoError> {
        self.query_memos_with_boundary(query, None, cursor, page_size)
    }

    /// Bounded memo query with an inclusive ordering boundary.
    ///
    /// This is the session-shaped counterpart to [`Self::query_memos`].
    ///
    /// # Errors
    ///
    /// Returns validation for an invalid boundary or page size, stale-cursor errors when the
    /// cursor belongs to another publication, and projection storage errors.
    pub fn query_memos_with_boundary(
        &self,
        query: &MemoQuery,
        boundary: Option<&MemoQueryBoundary>,
        cursor: Option<&PageCursor>,
        page_size: PageSize,
    ) -> Result<MemoPage, LomoError> {
        let start = cursor.map_or(MemoQueryStart::Head, MemoQueryStart::After);
        self.query_memos_starting_at(query, boundary, start, page_size)
    }

    /// Bounded memo query from an explicit start in the current query order.
    ///
    /// # Errors
    ///
    /// See [`query_memos_starting_at`].
    pub fn query_memos_starting_at(
        &self,
        query: &MemoQuery,
        boundary: Option<&MemoQueryBoundary>,
        start: MemoQueryStart<'_>,
        page_size: PageSize,
    ) -> Result<MemoPage, LomoError> {
        if has_search_text(query) {
            return self.search.search_memos(
                &self.opened.connection,
                true,
                SearchPageRequest {
                    text: query.search_text.as_deref(),
                    mode: StoreSearchMode::Fulltext,
                    filters: &query.filters,
                    sort: &query.sort,
                    boundary,
                    start,
                    page_size,
                },
            );
        }
        query_memos_starting_at(
            &self.opened.connection,
            query,
            boundary,
            start,
            page_size,
            self.high_water_revision,
        )
    }

    /// Executes an explicit `Fulltext` or `Fuzzy` Tantivy search page aligned with SQLite.
    ///
    /// # Errors
    ///
    /// Propagates query validation, cursor staleness, and storage errors.
    pub fn search_memos(&self, request: SearchPageRequest<'_>) -> Result<MemoPage, LomoError> {
        self.search
            .search_memos(&self.opened.connection, true, request)
    }

    /// Computes ordered `above` and `below` side evidence across both search modes.
    ///
    /// # Errors
    ///
    /// Propagates query validation and storage errors.
    pub fn search_window_sides(
        &self,
        query: &MemoQuery,
        mode: StoreSearchMode,
        memo_ids: &[String],
        head: Option<&PageCursor>,
        tail: Option<&PageCursor>,
    ) -> Result<MemoWindowSides, LomoError> {
        self.search.search_window_sides(
            &self.opened.connection,
            true,
            query,
            mode,
            memo_ids,
            head,
            tail,
        )
    }

    /// Lazily materializes and synchronizes the Tantivy search index ahead of user typing.
    ///
    /// # Errors
    ///
    /// Propagates Tantivy or SQLite read/sync errors.
    pub fn warmup_search_index(&self) -> Result<SearchIndexStats, LomoError> {
        self.search
            .warmup_with_connection(&self.opened.connection, true)
    }

    /// Compacts consumed `search_changelog` rows if a prior read-only sync deferred compaction.
    ///
    /// # Errors
    ///
    /// Propagates SQLite read/compaction errors.
    pub fn compact_synced_search_changelog(&self) -> Result<bool, LomoError> {
        self.search
            .compact_pending_changelog(&self.opened.connection)
    }

    /// Drops any retained mmap'd Tantivy search index handles to shed working-set memory.
    pub fn evict_search_index(&self) {
        self.search.evict_loaded();
    }

    /// Current lazy search index diagnostics without forcing initialization.
    #[must_use]
    pub fn search_index_stats(&self) -> SearchIndexStats {
        self.search.stats()
    }

    /// Bounded lightweight gallery query using `idx_memo_gallery` (no `COUNT(*)`).
    ///
    /// # Errors
    ///
    /// See [`query_gallery_page`].
    pub fn query_gallery_page(
        &self,
        start: MemoQueryStart<'_>,
        page_size: PageSize,
    ) -> Result<GalleryPage, LomoError> {
        query_gallery_page(
            &self.opened.connection,
            start,
            page_size,
            self.high_water_revision,
        )
    }

    /// Single memo snapshot (projection + Markdown body under the workspace root).
    ///
    /// # Errors
    ///
    /// See [`get_memo`].
    pub fn get_memo(&self, memo_id: &str) -> Result<Option<MemoSnapshot>, LomoError> {
        get_memo(&self.opened.connection, &self.workspace_root, memo_id)
    }

    /// Single memo projection without reading workspace bytes.
    ///
    /// # Errors
    ///
    /// See [`get_memo_projection`].
    pub fn get_memo_projection(&self, memo_id: &str) -> Result<Option<MemoSummary>, LomoError> {
        get_memo_projection(&self.opened.connection, memo_id)
    }

    /// Complete memo snapshot from the rebuildable app-private projection.
    ///
    /// # Errors
    ///
    /// See [`get_projected_memo`].
    pub fn get_projected_memo(&self, memo_id: &str) -> Result<Option<MemoSnapshot>, LomoError> {
        get_projected_memo(&self.opened.connection, memo_id)
    }

    /// Complete memo snapshots for a candidate set in bounded batched statements.
    ///
    /// # Errors
    ///
    /// See [`get_projected_memos`].
    pub fn get_projected_memos(&self, memo_ids: &[String]) -> Result<Vec<MemoSnapshot>, LomoError> {
        get_projected_memos(&self.opened.connection, memo_ids)
    }

    /// Minimal preview-render inputs for a candidate set in bounded batched statements.
    ///
    /// # Errors
    ///
    /// See [`get_memo_preview_sources`].
    pub fn get_memo_preview_sources(
        &self,
        memo_ids: &[String],
    ) -> Result<BTreeMap<String, MemoPreviewSource>, LomoError> {
        get_memo_preview_sources(&self.opened.connection, memo_ids)
    }

    /// Counts rows matching this query without transferring them (O(1) materialized count).
    ///
    /// # Errors
    ///
    /// See [`query_count`].
    pub fn query_count(&self, query: &MemoQuery) -> Result<u64, LomoError> {
        if has_search_text(query) {
            return self.search.search_count(
                &self.opened.connection,
                true,
                query,
                StoreSearchMode::Fulltext,
            );
        }
        query_count(&self.opened.connection, query)
    }

    /// Reads materialized word/character statistics rows for every active memo.
    ///
    /// # Errors
    ///
    /// See [`query_memo_statistics_rows`].
    pub fn memo_statistics_rows(&self) -> Result<Vec<MemoStatisticsRow>, LomoError> {
        query_memo_statistics_rows(&self.opened.connection)
    }

    /// Canonical fingerprint for one source document, shared by all projected memo siblings.
    ///
    /// # Errors
    ///
    /// Returns validation/corruption/storage errors from [`source_document_fingerprint`].
    pub fn source_document_fingerprint(
        &self,
        source_path: &str,
    ) -> Result<Option<String>, LomoError> {
        source_document_fingerprint(&self.opened.connection, source_path)
    }

    /// Active memo ids for one source document path.
    ///
    /// # Errors
    ///
    /// See [`active_memo_ids_for_source_path`].
    pub fn active_memo_ids_for_source_path(
        &self,
        source_path: &str,
    ) -> Result<Vec<String>, LomoError> {
        active_memo_ids_for_source_path(&self.opened.connection, source_path)
    }

    /// Every memo id projected from one source document path — active or trashed.
    ///
    /// # Errors
    ///
    /// Path validation or `SQLite` projection failures.
    pub fn memo_ids_for_source_path(&self, source_path: &str) -> Result<Vec<String>, LomoError> {
        memo_ids_for_source_path(&self.opened.connection, source_path)
    }

    /// Lists durable memo revisions in a bounded page.
    ///
    /// # Errors
    ///
    /// Propagates history validation and storage errors.
    pub fn list_memo_history(
        &self,
        memo_id: &str,
        cursor: Option<&str>,
        limit: usize,
    ) -> Result<MemoHistoryPage, LomoError> {
        list_memo_history(&self.opened.connection, memo_id, cursor, limit)
    }

    /// Commits a verified SAF mutation into this app-private projection only.
    ///
    /// User Markdown must already have been changed by the platform-action executor; this method
    /// never receives a workspace path and cannot write user bytes.
    ///
    /// # Errors
    ///
    /// Returns validation, conflict, corruption, or storage errors from the projection commit.
    pub fn commit_saf_projection_mutation(
        &mut self,
        mutation: &SafProjectionMutation,
    ) -> Result<SafProjectionCommitResult, LomoError> {
        let result =
            commit_saf_projection_mutation_on_connection(&self.opened.connection, mutation)?;
        self.high_water_revision = result.core_revision;
        self.event_sequence = result.event_sequence;
        Ok(result)
    }

    /// Commits facts returned by a completed Rust workspace document command.
    ///
    /// The document bytes have already been durably written by the workspace owner. This method
    /// only converges the rebuildable projection and advances its publication clocks; it never
    /// writes Markdown. It intentionally shares the same CAS/idempotency transaction as the SAF
    /// projection path so Direct and SAF mutations cannot diverge.
    ///
    /// # Errors
    ///
    /// Returns validation, conflict, corruption, or storage errors from the projection commit.
    pub fn commit_workspace_document_facts(
        &mut self,
        mutation: &SafProjectionMutation,
    ) -> Result<SafProjectionCommitResult, LomoError> {
        let result =
            commit_saf_projection_mutation_on_connection(&self.opened.connection, mutation)?;
        self.high_water_revision = result.core_revision;
        self.event_sequence = result.event_sequence;
        Ok(result)
    }

    /// Publishes memo and exact durable history facts in one SQLite transaction.
    ///
    /// # Errors
    /// Rejects invalid publications, stale projections and conflicting operation replays.
    pub fn publish_document(
        &mut self,
        publication: &DocumentPublication,
    ) -> Result<SafProjectionCommitResult, LomoError> {
        let result = rebuild::commit_document_publication_on_connection(
            &self.opened.connection,
            publication,
        )?;
        self.high_water_revision = result.core_revision;
        self.event_sequence = result.event_sequence;
        Ok(result)
    }

    /// Reports whether this projection already published a receipt for the operation.
    ///
    /// The committed-operation index is the durable terminal witness once the intent
    /// journal's bounded retired window has evicted an operation's receipt.
    ///
    /// # Errors
    /// Returns storage errors from the SQLite projection.
    pub fn operation_was_committed(&self, operation_id: &str) -> Result<bool, LomoError> {
        rebuild::operation_is_witnessed(&self.opened.connection, operation_id)
    }

    /// Acknowledges a reindexed frozen result, or an earlier edit attested by its immutable
    /// history and the final memo/document result of the same edit chain.
    ///
    /// # Errors
    /// Rejects any mismatch between the frozen publication and the rebuilt projection.
    pub fn acknowledge_rebuilt_publication(
        &mut self,
        publication: &DocumentPublication,
        clock: ProjectionClock,
        evidence: RebuiltPublicationEvidence<'_>,
    ) -> Result<SafProjectionCommitResult, LomoError> {
        rebuild::acknowledge_rebuilt_publication(
            &self.opened.connection,
            publication,
            clock,
            evidence,
        )
    }

    /// Publishes a pending SAF memo create projection before durable platform I/O.
    ///
    /// # Errors
    ///
    /// Returns validation, conflict, corruption, or storage errors from the pending-create transaction.
    pub fn begin_saf_memo_create(
        &mut self,
        begin: &SafMemoCreateBegin,
    ) -> Result<SafMemoCreateBeginResult, LomoError> {
        let result = begin_saf_memo_create_on_connection(&self.opened.connection, begin)?;
        self.high_water_revision = result.core_revision;
        self.event_sequence = result.event_sequence;
        Ok(result)
    }

    /// Removes a begun SAF memo create's pending projection when the pipeline fails.
    ///
    /// # Errors
    ///
    /// Returns validation or storage errors while removing the pending create.
    pub fn rollback_saf_memo_create(
        &mut self,
        operation_id: &str,
        memo_id: &str,
    ) -> Result<Option<SafMemoPublication>, LomoError> {
        let result =
            rollback_saf_memo_create_on_connection(&self.opened.connection, operation_id, memo_id)?;
        if let Some(publication) = &result {
            self.high_water_revision = publication.core_revision;
            self.event_sequence = publication.event_sequence;
        }
        Ok(result)
    }

    /// Reads one cached SAF document handle entry from `saf_doc_cache`.
    ///
    /// # Errors
    ///
    /// See [`get_saf_doc_cache`].
    pub fn saf_doc_cache_get(
        &self,
        tree_uri: &str,
        parent_doc_id: &str,
        display_name: &str,
    ) -> Result<Option<SafDocCacheEntry>, LomoError> {
        get_saf_doc_cache(
            &self.opened.connection,
            tree_uri,
            parent_doc_id,
            display_name,
        )
    }

    /// Lists cached SAF child handles under `(tree_uri, parent_doc_id)`.
    ///
    /// # Errors
    ///
    /// See [`list_saf_doc_cache_children`].
    pub fn saf_doc_cache_list_children(
        &self,
        tree_uri: &str,
        parent_doc_id: &str,
    ) -> Result<Vec<SafDocCacheEntry>, LomoError> {
        list_saf_doc_cache_children(&self.opened.connection, tree_uri, parent_doc_id)
    }

    /// Batch-upserts cached SAF child handles into `saf_doc_cache`.
    ///
    /// # Errors
    ///
    /// See [`upsert_saf_doc_cache_batch`].
    pub fn saf_doc_cache_upsert_batch(
        &mut self,
        entries: &[SafDocCacheEntry],
    ) -> Result<(), LomoError> {
        upsert_saf_doc_cache_batch(&mut self.opened.connection, entries)
    }

    /// Deletes one cached SAF child handle entry.
    ///
    /// # Errors
    ///
    /// See [`delete_saf_doc_cache_entry`].
    pub fn saf_doc_cache_delete_entry(
        &self,
        tree_uri: &str,
        parent_doc_id: &str,
        display_name: &str,
    ) -> Result<(), LomoError> {
        delete_saf_doc_cache_entry(
            &self.opened.connection,
            tree_uri,
            parent_doc_id,
            display_name,
        )
    }

    /// Deletes cached SAF entries matching `document_id` or parented by `document_id`.
    ///
    /// # Errors
    ///
    /// See [`delete_saf_doc_cache_subtree`].
    pub fn saf_doc_cache_delete_subtree(
        &self,
        tree_uri: &str,
        document_id: &str,
    ) -> Result<(), LomoError> {
        delete_saf_doc_cache_subtree(&self.opened.connection, tree_uri, document_id)
    }

    /// Clears all cached SAF handles for `tree_uri`.
    ///
    /// # Errors
    ///
    /// See [`clear_saf_doc_cache_for_tree`].
    pub fn saf_doc_cache_clear_tree(&self, tree_uri: &str) -> Result<(), LomoError> {
        clear_saf_doc_cache_for_tree(&self.opened.connection, tree_uri)
    }

    /// Aggregate stats.
    ///
    /// # Errors
    ///
    /// See [`query_stats`].
    pub fn stats(&self) -> Result<StoreStats, LomoError> {
        query_stats(&self.opened.connection)
    }

    /// Complete active sidebar aggregate without memo pagination.
    ///
    /// # Errors
    ///
    /// See [`query_sidebar_projection`].
    pub fn sidebar_projection(&self) -> Result<SidebarProjection, LomoError> {
        query_sidebar_projection(&self.opened.connection)
    }

    /// Coarse local sync snapshot (path/digest/revision/media; no full-text bulk).
    ///
    /// # Errors
    ///
    /// See [`snapshot_sync_view`].
    pub fn snapshot_sync_view(&self) -> Result<SyncLocalSnapshot, LomoError> {
        snapshot_sync_view(
            &self.opened.connection,
            &self.workspace_root,
            self.high_water_revision,
        )
    }

    /// Applies a local sync mutation batch on the Direct host through prepare → verify → commit.
    ///
    /// Same expected-revision memo machine as user edits; media under generation fence.
    ///
    /// # Errors
    ///
    /// See [`apply_local_sync_batch_direct`].
    pub fn apply_local_sync_batch(
        &mut self,
        batch: &LocalSyncMutationBatch,
    ) -> Result<LocalSyncCommitResult, LomoError> {
        let gate = self.write_gate();
        apply_local_sync_batch_direct(
            &self.workspace_root,
            &self.opened.connection,
            gate,
            &mut self.high_water_revision,
            &mut self.event_sequence,
            batch,
        )
    }

    /// Prepares a sync apply (platform actions + deferred commit mutations).
    ///
    /// # Errors
    ///
    /// See [`prepare_sync_apply`].
    pub fn prepare_sync_apply(
        &self,
        batch: &LocalSyncMutationBatch,
    ) -> Result<PreparedSyncApply, LomoError> {
        prepare_sync_apply(&self.workspace_root, batch)
    }

    /// Commits after platform results are verified (SAF executor or Direct).
    ///
    /// # Errors
    ///
    /// See [`commit_sync_apply`].
    pub fn commit_sync_apply(
        &mut self,
        prepared: &PreparedSyncApply,
        platform_results: &[SyncPlatformActionResult],
    ) -> Result<LocalSyncCommitResult, LomoError> {
        let gate = self.write_gate();
        commit_sync_apply(
            &self.workspace_root,
            &self.opened.connection,
            gate,
            &mut self.high_water_revision,
            &mut self.event_sequence,
            prepared,
            platform_results,
        )
    }

    /// Builds a reminder plan using app-private snooze state.
    ///
    /// # Errors
    ///
    /// See [`query_reminder_plan`].
    pub fn query_reminder_plan(
        &self,
        query: &ReminderQuery,
        snooze: &SnoozeStore,
    ) -> Result<ReminderPlan, LomoError> {
        query_reminder_plan(query, snooze)
    }

    /// Applies a reminder command (token plan and/or snooze mutate).
    ///
    /// # Errors
    ///
    /// See [`apply_reminder_command`].
    pub fn apply_reminder_command(
        &self,
        command: &ReminderCommand,
        snooze: &mut SnoozeStore,
    ) -> Result<ReminderCommandResult, LomoError> {
        apply_reminder_command(command, snooze)
    }

    /// Runs rebuild (process-death resumable). Drops the live connection first so the file can be
    /// replaced, then reopens. Matching workspace fingerprints skip the rewrite and leave the
    /// publication clock unchanged.
    ///
    /// # Errors
    ///
    /// See [`run_rebuild`].
    pub fn rebuild(self, batch_size: usize) -> Result<(Self, RebuildResult), LomoError> {
        if let Ok(Some(result)) = rebuild::try_reconcile_direct(
            &self.workspace_root,
            &self.opened.connection,
            self.high_water_revision,
        ) {
            return Ok((self, result));
        }
        let root = self.workspace_root.clone();
        drop(self);
        let result = run_rebuild(&root, batch_size)?;
        let mut store = Self::open(&root)?;
        // Publish one full revision after successful rebuild.
        store.high_water_revision = store
            .high_water_revision
            .checked_add(1)
            .ok_or_else(|| store_validation("revision_overflow", "core revision overflow"))?;
        store.event_sequence = store.event_sequence.checked_add(1).ok_or_else(|| {
            store_validation("event_sequence_overflow", "event sequence overflow")
        })?;
        write_meta_u64(
            &store.opened.connection,
            "high_water_revision",
            store.high_water_revision,
        )?;
        write_meta_u64(
            &store.opened.connection,
            "event_sequence",
            store.event_sequence,
        )?;
        let high_water_revision = store.high_water_revision;
        Ok((
            store,
            RebuildResult {
                memos_indexed: result.memos_indexed,
                file_count: result.file_count,
                attachment_count: result.attachment_count,
                workspace_digest: result.workspace_digest,
                store_digest: result.store_digest,
                corrupt_lomo_isolated: result.corrupt_lomo_isolated,
                high_water_revision,
                rewritten: true,
            },
        ))
    }
}

/// Open diagnostics snapshot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OpenInfo {
    pub foreign_keys: bool,
    pub journal_mode: String,
    pub user_version: u32,
    pub busy_timeout_ms: u32,
    pub integrity_ok: bool,
    pub full_integrity_checked: bool,
    pub database_path: PathBuf,
}

pub(crate) fn read_meta_u64(
    connection: &rusqlite::Connection,
    key: &str,
) -> Result<u64, LomoError> {
    let value: String = connection
        .query_row(
            "SELECT value FROM store_meta WHERE key = ?1",
            params![key],
            |row| row.get(0),
        )
        .map_err(|err| from_sqlite(&err))?;
    value
        .parse::<u64>()
        .map_err(|_parse| store_validation("invalid_meta_u64", "store_meta value is not u64"))
}

fn read_meta_u64_optional(connection: &rusqlite::Connection, key: &str) -> Result<u64, LomoError> {
    read_meta_optional(connection, key)?.map_or(Ok(0), |value| {
        value
            .parse::<u64>()
            .map_err(|_parse| store_validation("invalid_meta_u64", "store_meta value is not u64"))
    })
}

/// `INSERT OR IGNORE` + `UPDATE` keeps the counter correct across resets: the row may be
/// absent (fresh store) or carry any prior total.
fn increment_meta_u64(
    connection: &rusqlite::Connection,
    key: &str,
    delta: u64,
) -> Result<(), LomoError> {
    connection
        .execute(
            "INSERT INTO store_meta(key, value) VALUES(?1, ?2) \
             ON CONFLICT(key) DO UPDATE SET value = CAST(store_meta.value AS INTEGER) + ?2",
            params![key, delta.to_string()],
        )
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

fn write_meta_u64(
    connection: &rusqlite::Connection,
    key: &str,
    value: u64,
) -> Result<(), LomoError> {
    write_meta_string(connection, key, &value.to_string())
}

fn write_meta_string(
    connection: &rusqlite::Connection,
    key: &str,
    value: &str,
) -> Result<(), LomoError> {
    connection
        .execute(
            "INSERT INTO store_meta(key, value) VALUES(?1, ?2) \
             ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            params![key, value],
        )
        .map_err(|err| from_sqlite(&err))?;
    Ok(())
}

fn read_meta_optional(
    connection: &rusqlite::Connection,
    key: &str,
) -> Result<Option<String>, LomoError> {
    match connection.query_row(
        "SELECT value FROM store_meta WHERE key = ?1",
        params![key],
        |row| row.get(0),
    ) {
        Ok(value) => Ok(Some(value)),
        Err(SqliteError::QueryReturnedNoRows) => Ok(None),
        Err(error) => Err(from_sqlite(&error)),
    }
}

fn has_search_text(query: &MemoQuery) -> bool {
    query
        .search_text
        .as_deref()
        .is_some_and(|text| !text.trim().is_empty())
}

fn store_validation(code: &str, diagnostic: &str) -> LomoError {
    match LomoError::from_platform_boundary(
        ErrorCategory::Validation,
        code,
        RetryDisposition::Never,
        None,
        None,
        diagnostic,
    ) {
        Ok(error) | Err(error) => error,
    }
}

pub use media_index::{CachedImagePreview, ImagePreviewTier, MediaLocation};
