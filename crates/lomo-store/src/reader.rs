//! Bounded, read-only projection connection for concurrent WAL queries.
//!
//! A [`StoreReader`] never creates or migrates a database.  The writable [`crate::Store`] owns
//! schema lifecycle and publication clocks; a reader only opens an already-admitted projection,
//! starts a short SQLite snapshot, and refreshes the high-water revision inside that snapshot.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use rusqlite::{Connection, OpenFlags};

use crate::error::{from_sqlite, validation};
use crate::open::{database_path, quick_integrity};
use crate::search::{SearchCoordinator, SearchIndexStats, SearchPageRequest, StoreSearchMode};
use crate::{
    GalleryPage, HistoryAttachmentRef, HistoryRevisionBody, MemoHistoryPage, MemoPage,
    MemoPreviewSource, MemoQuery, MemoQueryBoundary, MemoQueryStart, MemoSnapshot,
    MemoStatisticsRow, MemoSummary, MemoWindowSides, PageCursor, ProjectedAttachmentRef,
    SidebarProjection, StoreStats, active_memo_ids_for_source_path, get_memo,
    get_memo_preview_sources, get_memo_projection, get_projected_memo, get_projected_memos,
    list_history_attachment_refs, list_history_revision_bodies, list_memo_history,
    list_projected_attachment_refs, query_count, query_gallery_page, query_memo_statistics_rows,
    query_memos_starting_at, query_sidebar_projection, query_stats, source_document_fingerprint,
};
use crate::{history_record_owner, memo_source_path, purged_memo_ids, trashed_memo_ids};
use lomo_core::{LomoError, PageSize};

/// A read-only connection bound to one admitted projection.
///
/// The connection is deliberately single-use at a time; `StoreHandle` supplies bounded pooling
/// above this type.  Every public read runs inside one deferred SQLite transaction so the page,
/// its attachments/tags, and its high-water revision are one snapshot.
pub struct StoreReader {
    workspace_root: PathBuf,
    connection: Connection,
    search: Arc<SearchCoordinator>,
}

impl std::fmt::Debug for StoreReader {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("StoreReader")
            .field("workspace_root", &self.workspace_root)
            .field("database_path", &database_path(&self.workspace_root))
            .finish_non_exhaustive()
    }
}

impl StoreReader {
    /// Opens an existing projection and admits its schema. Full file checks run during maintenance.
    ///
    /// # Errors
    ///
    /// Returns a storage/validation error when the projection is missing, has an unsupported
    /// schema, or has unreadable metadata.
    pub fn open(workspace_root: impl AsRef<Path>) -> Result<Self, LomoError> {
        let workspace_root = workspace_root.as_ref().to_path_buf();
        let path = database_path(&workspace_root);
        let connection = Connection::open_with_flags(&path, OpenFlags::SQLITE_OPEN_READ_ONLY)
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "foreign_keys", "ON")
            .map_err(|error| from_sqlite(&error))?;
        connection
            .busy_timeout(std::time::Duration::from_millis(u64::from(
                crate::BUSY_TIMEOUT_MS,
            )))
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "temp_store", "MEMORY")
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "cache_size", -4096_i32)
            .map_err(|error| from_sqlite(&error))?;
        connection
            .pragma_update(None, "mmap_size", 67_108_864_i64)
            .map_err(|error| from_sqlite(&error))?;

        let user_version: i64 = connection
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .map_err(|error| from_sqlite(&error))?;
        let user_version = u32::try_from(user_version)
            .map_err(|_error| validation("invalid_user_version", "user_version out of u32"))?;
        if user_version != crate::STORE_SCHEMA_VERSION {
            return Err(validation(
                "reader_schema_not_admitted",
                "readers require the current schema admitted by the writable store",
            ));
        }
        let _revision = crate::read_meta_u64(&connection, "high_water_revision")?;
        crate::content_db::register_reader(&connection, &path)?;
        let search = SearchCoordinator::for_root(&workspace_root);
        Ok(Self {
            workspace_root,
            connection,
            search,
        })
    }

    /// Runs one projection read in a consistent SQLite snapshot.
    pub(crate) fn snapshot<R>(
        &self,
        f: impl FnOnce(&Connection, u64) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        let transaction = self
            .connection
            .unchecked_transaction()
            .map_err(|error| from_sqlite(&error))?;
        let high_water_revision = crate::read_meta_u64(&transaction, "high_water_revision")?;
        let result = f(&transaction, high_water_revision)?;
        transaction.commit().map_err(|error| from_sqlite(&error))?;
        Ok(result)
    }

    /// Checks the hot projection and the separate body cache using read-only connections.
    /// # Errors
    /// Returns corruption or storage errors from either database.
    pub fn verify_projection_integrity(&self) -> Result<u64, LomoError> {
        self.snapshot(|connection, revision| {
            if !quick_integrity(connection)? {
                return Err(crate::error::corruption(
                    "sqlite_integrity_failed",
                    "store.db did not pass SQLite quick_check",
                ));
            }
            crate::content_db::verify_integrity(&database_path(&self.workspace_root))?;
            Ok(revision)
        })
    }

    /// Reads cached image metadata on a concurrent WAL reader without locking the writer.
    ///
    /// # Errors
    /// Propagates SQLite read errors.
    pub fn lookup_media_index(
        &self,
        source_key: &str,
        size: u64,
        source_stamp: &str,
    ) -> Result<Option<lomo_media::ImageMetadata>, LomoError> {
        self.snapshot(|connection, _revision| {
            crate::media_index::lookup_media_index(connection, source_key, size, source_stamp)
        })
    }

    /// Reads the projection publication clock from `store_meta` without locking the writer.
    ///
    /// # Errors
    /// Propagates SQLite read errors.
    pub fn projection_clock(&self) -> Result<crate::ProjectionClock, LomoError> {
        self.snapshot(|connection, _revision| crate::read_projection_clock(connection))
    }

    /// Reads `high_water_revision` from `store_meta` on a concurrent WAL reader.
    ///
    /// # Errors
    /// Propagates SQLite read errors.
    pub fn high_water_revision(&self) -> Result<u64, LomoError> {
        self.snapshot(|connection, _revision| {
            crate::read_meta_u64(connection, "high_water_revision")
        })
    }

    fn snapshot_at<R>(
        &self,
        expected_revision: u64,
        read: impl FnOnce(&Connection) -> Result<R, LomoError>,
    ) -> Result<R, LomoError> {
        self.snapshot(|connection, revision| {
            if revision != expected_revision {
                return Err(validation(
                    "stale_projection",
                    "projection changed while reading; repeat the query",
                ));
            }
            read(connection)
        })
    }

    /// Walks a projection using the same ordering and cursors as the list without counting ranks.
    ///
    /// # Errors
    /// Returns cursor, snapshot, and projection read errors.
    pub fn query_memo_walk_page(
        &self,
        query: &MemoQuery,
        cursor: Option<&PageCursor>,
        page_size: PageSize,
        revision: u64,
    ) -> Result<(Vec<MemoSummary>, Option<PageCursor>), LomoError> {
        if query.has_search_text() {
            return self.search.search_walk_page_at(
                &self.connection,
                false,
                query,
                cursor,
                page_size,
                revision,
            );
        }
        self.snapshot_at(revision, |connection| {
            crate::query::query_memo_walk_page(connection, query, cursor, page_size, revision)
        })
    }

    /// Plans one bounded platform window from the indexed active reminders in a single snapshot.
    ///
    /// # Errors
    /// Reports storage failures, invalid reminder projections and unresolved local times.
    pub fn reminder_window(
        &self,
        query: &crate::ReminderQuery,
        snooze: &crate::SnoozeStore,
    ) -> Result<(u64, crate::ReminderWindow), LomoError> {
        self.snapshot(|connection, revision| {
            Ok((
                revision,
                crate::reminder::read_window(connection, query, snooze)?,
            ))
        })
    }

    /// Bounded memo query with a revision-coupled cursor.
    ///
    /// # Errors
    ///
    /// Returns cursor validation or projection storage errors.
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
    /// # Errors
    ///
    /// Returns cursor/boundary validation or projection storage errors.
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
    /// Returns cursor/boundary validation or projection storage errors.
    pub fn query_memos_starting_at(
        &self,
        query: &MemoQuery,
        boundary: Option<&MemoQueryBoundary>,
        start: MemoQueryStart<'_>,
        page_size: PageSize,
    ) -> Result<MemoPage, LomoError> {
        if query.has_search_text() {
            return self.search.search_memos(
                &self.connection,
                false,
                SearchPageRequest {
                    text: query.search_text.as_deref(),
                    mode: StoreSearchMode::Fulltext,
                    filters: &query.filters,
                    sort: &query.sort,
                    boundary,
                    start,
                    page_size,
                    cancel: None,
                },
            );
        }
        self.snapshot(|connection, revision| {
            query_memos_starting_at(connection, query, boundary, start, page_size, revision)
        })
    }

    /// Executes an explicit `Fulltext` or `Fuzzy` Tantivy search page aligned with SQLite.
    ///
    /// # Errors
    ///
    /// Propagates query validation, cursor staleness, and storage errors.
    pub fn search_memos(&self, request: SearchPageRequest<'_>) -> Result<MemoPage, LomoError> {
        self.search.search_memos(&self.connection, false, request)
    }

    /// Searches without computing absolute result counts.
    /// # Errors
    /// Propagates query, cursor, and snapshot errors.
    pub fn search_window(
        &self,
        request: SearchPageRequest<'_>,
    ) -> Result<crate::query::MemoCursorWindow, LomoError> {
        self.search.search_window(&self.connection, request)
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
        self.search
            .search_window_sides(&self.connection, false, query, mode, memo_ids, head, tail)
    }

    /// Lazily materializes and synchronizes the Tantivy search index ahead of user typing.
    ///
    /// # Errors
    ///
    /// Propagates Tantivy or SQLite read/sync errors.
    pub fn warmup_search_index(&self) -> Result<SearchIndexStats, LomoError> {
        self.search.warmup_with_connection(&self.connection, false)
    }

    /// Current lazy search index diagnostics without forcing initialization.
    #[must_use]
    pub fn search_index_stats(&self) -> SearchIndexStats {
        self.search.stats()
    }

    /// Queries one lightweight gallery page using `idx_memo_gallery`.
    ///
    /// # Errors
    ///
    /// Returns cursor validation, corruption, or projection storage errors.
    pub fn query_gallery_page(
        &self,
        start: MemoQueryStart<'_>,
        page_size: PageSize,
    ) -> Result<GalleryPage, LomoError> {
        self.snapshot(|connection, revision| {
            query_gallery_page(connection, start, page_size, revision)
        })
    }

    /// Queries complete mosaic bands that can be retired with their paging page.
    /// # Errors
    /// Returns cursor, calendar, or projection storage errors.
    pub fn query_gallery_grid_page(
        &self,
        start: MemoQueryStart<'_>,
        page_size: PageSize,
        zone: &jiff::tz::TimeZone,
    ) -> Result<GalleryPage, LomoError> {
        self.snapshot(|connection, revision| {
            crate::query::query_gallery_page_with_layout(
                connection,
                start,
                page_size,
                revision,
                Some(zone),
            )
        })
    }

    /// Loads a complete Direct memo snapshot (projection plus workspace body).
    ///
    /// # Errors
    ///
    /// Returns projection or workspace body storage errors.
    pub fn get_memo(&self, memo_id: &str) -> Result<Option<MemoSnapshot>, LomoError> {
        self.snapshot(|connection, _revision| get_memo(connection, &self.workspace_root, memo_id))
    }

    /// Loads one memo projection without body bytes.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn get_memo_projection(&self, memo_id: &str) -> Result<Option<MemoSummary>, LomoError> {
        self.snapshot(|connection, _revision| get_memo_projection(connection, memo_id))
    }

    /// Loads a complete memo snapshot from the app-private projection body column.
    ///
    /// # Errors
    ///
    /// Returns projection storage or incomplete-projection validation errors.
    pub fn get_projected_memo(&self, memo_id: &str) -> Result<Option<MemoSnapshot>, LomoError> {
        self.snapshot(|connection, _revision| get_projected_memo(connection, memo_id))
    }

    /// Loads complete memo snapshots for a candidate set inside one consistent snapshot.
    ///
    /// # Errors
    ///
    /// Returns projection storage or incomplete-projection validation errors.
    pub fn get_projected_memos(&self, memo_ids: &[String]) -> Result<Vec<MemoSnapshot>, LomoError> {
        self.snapshot(|connection, _revision| get_projected_memos(connection, memo_ids))
    }

    /// Visits one binding page of borrowed memo bodies at a known projection revision.
    ///
    /// # Errors
    /// Rejects stale revisions, absent or incomplete rows, invalid batch sizes and visitor errors.
    pub fn visit_projected_bodies(
        &self,
        expected_revision: u64,
        memo_ids: &[&str],
        visit: impl FnMut(&str, &str) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        self.snapshot_at(expected_revision, |connection| {
            crate::query::visit_projected_bodies(connection, memo_ids, visit)
        })
    }

    /// Loads minimal preview-render inputs for candidate memos inside one consistent snapshot.
    ///
    /// # Errors
    ///
    /// Returns projection storage or corruption errors when a revision is negative.
    pub fn get_memo_preview_sources(
        &self,
        memo_ids: &[String],
    ) -> Result<BTreeMap<String, MemoPreviewSource>, LomoError> {
        self.snapshot(|connection, _revision| get_memo_preview_sources(connection, memo_ids))
    }

    /// Counts rows matching a query without transferring summaries.
    ///
    /// # Errors
    ///
    /// Returns query validation or projection storage errors.
    pub fn query_count(&self, query: &MemoQuery) -> Result<u64, LomoError> {
        if query.has_search_text() {
            return self.search.search_count(
                &self.connection,
                false,
                query,
                StoreSearchMode::Fulltext,
            );
        }
        self.snapshot(|connection, _revision| query_count(connection, query))
    }

    /// Which of `memo_ids` satisfy `query` and sort strictly above `head` /
    /// strictly below `tail` — the ordered side evidence a bounded-window
    /// refresh merge replays.
    ///
    /// # Errors
    ///
    /// Returns query validation or projection storage errors.
    pub fn matching_memo_window(
        &self,
        query: &MemoQuery,
        memo_ids: &[String],
        head: Option<&PageCursor>,
        tail: Option<&PageCursor>,
    ) -> Result<MemoWindowSides, LomoError> {
        if query.has_search_text() {
            return self.search.search_window_sides(
                &self.connection,
                false,
                query,
                StoreSearchMode::Fulltext,
                memo_ids,
                head,
                tail,
            );
        }
        self.snapshot(|connection, _revision| {
            crate::query::memos_matching_window(connection, query, memo_ids, head, tail)
        })
    }

    /// Reads compact materialized statistics rows.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn memo_statistics_rows(&self) -> Result<Vec<MemoStatisticsRow>, LomoError> {
        self.snapshot(|connection, _revision| query_memo_statistics_rows(connection))
    }

    /// Visits time aggregates and reads tag totals under one projection snapshot.
    ///
    /// # Errors
    /// Returns storage errors and errors from the visitor.
    pub fn visit_statistics(
        &self,
        zone: &jiff::tz::TimeZone,
        exact_time_range: Option<(i64, i64)>,
        visit: impl FnMut(crate::StatisticsBucket) -> Result<(), LomoError>,
    ) -> Result<Vec<crate::SidebarTagCount>, LomoError> {
        self.snapshot(|connection, _revision| {
            crate::statistics_projection::visit_statistics_buckets(
                connection,
                zone,
                exact_time_range,
                visit,
            )?;
            crate::query::query_active_tag_counts(connection)
        })
    }

    /// Reads the complete active sidebar projection.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn sidebar_projection(&self) -> Result<SidebarProjection, LomoError> {
        self.snapshot(|connection, _revision| query_sidebar_projection(connection))
    }

    /// Reads the active tag totals from the materialized projection.
    ///
    /// # Errors
    /// Returns projection storage errors.
    pub fn active_tag_counts(&self) -> Result<Vec<crate::SidebarTagCount>, LomoError> {
        self.snapshot(|connection, _revision| crate::query::query_active_tag_counts(connection))
    }

    /// Reads aggregate store stats.
    ///
    /// # Errors
    ///
    /// Returns projection storage or missing-stat validation errors.
    pub fn stats(&self) -> Result<StoreStats, LomoError> {
        self.snapshot(|connection, _revision| query_stats(connection))
    }

    /// Reads the canonical source-document fingerprint.
    ///
    /// # Errors
    ///
    /// Returns source-path validation, projection corruption, or storage errors.
    pub fn source_document_fingerprint(
        &self,
        source_path: &str,
    ) -> Result<Option<String>, LomoError> {
        self.snapshot(|connection, _revision| source_document_fingerprint(connection, source_path))
    }

    /// Active memo ids for one source document path.
    ///
    /// # Errors
    ///
    /// Returns source-path validation or projection storage errors.
    pub fn active_memo_ids_for_source_path(
        &self,
        source_path: &str,
    ) -> Result<Vec<String>, LomoError> {
        self.snapshot(|connection, _revision| {
            active_memo_ids_for_source_path(connection, source_path)
        })
    }

    /// Reads one bounded memo history page.
    ///
    /// # Errors
    ///
    /// Returns history cursor validation or projection storage errors.
    pub fn list_memo_history(
        &self,
        memo_id: &str,
        cursor: Option<&str>,
        limit: usize,
    ) -> Result<MemoHistoryPage, LomoError> {
        self.snapshot(|connection, _revision| list_memo_history(connection, memo_id, cursor, limit))
    }

    /// Loads one selected revision without walking earlier pages or decoding other bodies.
    ///
    /// # Errors
    /// Rejects an unknown or foreign record and reports storage errors.
    pub fn history_record_body(&self, memo_id: &str, record_id: &str) -> Result<String, LomoError> {
        self.snapshot(|connection, _revision| {
            use rusqlite::OptionalExtension;
            connection.query_row(
                "SELECT lomo_read_body(content) FROM revision_index \
                 WHERE memo_id=?1 AND history_record_id=?2 AND content IS NOT NULL AND file_fingerprint IS NOT NULL",
                rusqlite::params![memo_id, record_id], |row| row.get(0)
            ).optional().map_err(|error| from_sqlite(&error))?
             .ok_or_else(|| validation("history_revision_missing", "memo has no such history record"))
        })
    }

    /// Browses projected attachment paths with bounded owner previews.
    ///
    /// # Errors
    /// Returns projection storage or path decoding failures.
    pub fn attachment_page(
        &self,
        edge: Option<(&lomo_core::RelativeWorkspacePath, bool)>,
        page_size: PageSize,
    ) -> Result<crate::AttachmentBrowserPage, LomoError> {
        self.snapshot(|connection, _revision| {
            crate::query::query_attachment_page(connection, edge, page_size)
        })
    }

    /// Lists every projected attachment reference (all types, live and trashed owners) in one scan.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn list_projected_attachment_refs(&self) -> Result<Vec<ProjectedAttachmentRef>, LomoError> {
        self.snapshot(|connection, _revision| list_projected_attachment_refs(connection))
    }

    /// Reads the in-window history revision bodies for the media keep-set in one query.
    ///
    /// # Errors
    ///
    /// Returns validation for a zero window and corruption when an in-window revision has no
    /// projected body.
    pub fn list_history_revision_bodies(
        &self,
        retention_revisions: usize,
    ) -> Result<Vec<HistoryRevisionBody>, LomoError> {
        self.snapshot(|connection, _revision| {
            list_history_revision_bodies(connection, retention_revisions)
        })
    }

    /// Reads the materialized in-window history attachment references in one query.
    ///
    /// # Errors
    ///
    /// Returns validation for a zero window and projection storage errors.
    pub fn list_history_attachment_refs(
        &self,
        retention_revisions: usize,
    ) -> Result<Vec<HistoryAttachmentRef>, LomoError> {
        self.snapshot(|connection, _revision| {
            list_history_attachment_refs(connection, retention_revisions)
        })
    }

    /// Unique durable source paths and their verified fingerprints in this snapshot.
    ///
    /// # Errors
    /// Returns storage failures or corruption when rows for one document disagree.
    pub fn sync_document_fingerprints(&self) -> Result<Vec<(String, String)>, LomoError> {
        self.snapshot(|connection, _revision| crate::query::sync_document_fingerprints(connection))
    }

    /// Memo owning a durable history record id, when projected.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn history_record_owner(&self, record_id: &str) -> Result<Option<String>, LomoError> {
        self.snapshot(|connection, _revision| history_record_owner(connection, record_id))
    }

    /// Memo identities with a durable trash record row.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn trashed_memo_ids(&self) -> Result<std::collections::BTreeSet<String>, LomoError> {
        self.snapshot(|connection, _revision| trashed_memo_ids(connection))
    }

    /// Memo identities with a durable purge tombstone row.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn purged_memo_ids(&self) -> Result<std::collections::BTreeSet<String>, LomoError> {
        self.snapshot(|connection, _revision| purged_memo_ids(connection))
    }

    /// Source document path recorded for one memo, including trashed rows.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn memo_source_path(&self, memo_id: &str) -> Result<Option<String>, LomoError> {
        self.snapshot(|connection, _revision| memo_source_path(connection, memo_id))
    }

    /// Streams root and flat `images/` paths from one snapshot without retaining the listing.
    ///
    /// # Errors
    ///
    /// Returns projection storage errors.
    pub fn visit_legacy_layout_paths(&self, mut visit: impl FnMut(&str)) -> Result<(), LomoError> {
        self.snapshot(|connection, _revision| {
            let mut statement = connection
                .prepare(
                    "SELECT path FROM file_listing
                     WHERE instr(path, '/') = 0
                        OR (path >= 'images/' AND path < 'images0' AND instr(substr(path, 8), '/') = 0)",
                )
                .map_err(|error| from_sqlite(&error))?;
            let mut rows = statement.query([]).map_err(|error| from_sqlite(&error))?;
            while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
                let path = row
                    .get_ref(0)
                    .map_err(|error| from_sqlite(&error))?
                    .as_str()
                    .map_err(|error| crate::error::corruption("invalid_listing_path", &error.to_string()))?;
                visit(path);
            }
            Ok(())
        })
    }
}
