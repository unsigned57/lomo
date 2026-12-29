//! Conversions between the `BoltFFI` schema and the Rust store.

use boltffi::data;
use lomo_application::{
    MemoFilters, MemoQuery, MemoQueryStart, MemoSort, MemoSortField, PageCursor, SortDirection,
};
use lomo_core::{ErrorCategory, LomoError, RetryDisposition};
use lomo_store::{self as store, MemoQueryBoundary};

use crate::EngineError;

/// Opaque page cursor for Kotlin (pipe-encoded store cursor; not SQL).
#[data]
#[derive(Clone, Debug, Default)]
pub struct StorePageCursor {
    pub encoded: String,
}

#[data]
#[derive(Clone, Debug, Default)]
pub struct StoreMemoFilters {
    pub tag: Option<String>,
    pub tag_subtree: bool,
    pub date_from_inclusive_ms: Option<i64>,
    pub date_until_exclusive_ms: Option<i64>,
    pub has_todo: Option<bool>,
    pub has_attachment: Option<bool>,
    pub has_url: Option<bool>,
    pub pinned_only: bool,
    pub include_trash: bool,
    pub trash_only: bool,
}

#[data]
#[derive(Clone, Debug, Default)]
pub struct StoreMemoQueryBoundary {
    pub is_pinned: bool,
    pub primary_sort_ms: i64,
    pub created_at_ms: i64,
    pub memo_id: String,
}

#[data]
#[derive(Clone, Debug, Default)]
pub struct StoreMemoQuery {
    pub search_text: Option<String>,
    pub filters: StoreMemoFilters,
    pub sort: StoreMemoSort,
    pub boundary: Option<StoreMemoQueryBoundary>,
}

#[data]
#[derive(Clone, Copy, Debug, Default)]
pub enum StoreMemoSortField {
    #[default]
    CreatedAt,
    UpdatedAt,
    ReviewMonth,
    ReviewRandom,
}

#[data]
#[derive(Clone, Copy, Debug, Default)]
pub enum StoreSortDirection {
    Ascending,
    #[default]
    Descending,
}

#[data]
#[derive(Clone, Debug, Default)]
pub struct StoreMemoSort {
    pub field: StoreMemoSortField,
    pub direction: StoreSortDirection,
    pub seed: i64,
    pub time_zone: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoSummary {
    pub memo_id: String,
    pub source_path: String,
    pub time_part: String,
    pub file_fingerprint: String,
    pub updated_at_ms: i64,
    pub created_at_ms: i64,
    pub has_todo: bool,
    pub has_url: bool,
    pub has_attachment: bool,
    pub is_pinned: bool,
    pub is_trashed: bool,
    pub body_preview: String,
    pub content_revision: u64,
    pub rank: Option<f64>,
    pub tags: Vec<String>,
    pub image_urls: Vec<String>,
    pub reminders: Vec<crate::WorkspaceReminderReference>,
    /// Row was published by a begun create whose durable commit has not landed yet.
    pub is_pending: bool,
    pub backlink_count: u32,
    pub char_count: i64,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoPage {
    pub items: Vec<StoreMemoSummary>,
    pub next_cursor: Option<StorePageCursor>,
    pub prev_cursor: Option<StorePageCursor>,
    pub items_before: u64,
    pub items_after: u64,
    pub high_water_revision: u64,
    pub query_fingerprint: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreGalleryImageGeometry {
    pub source_key: String,
    pub width: u32,
    pub height: u32,
    pub placeholder_argb: Option<u32>,
    pub thumbhash: Vec<u8>,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreGalleryItem {
    pub memo_id: String,
    pub source_path: String,
    pub time_part: String,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
    pub is_pinned: bool,
    pub content_revision: u64,
    pub file_fingerprint: String,
    pub image_urls: Vec<String>,
    pub layout_band_id: Option<String>,
    pub primary_image_geometry: Option<StoreGalleryImageGeometry>,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreGalleryPage {
    pub items: Vec<StoreGalleryItem>,
    pub next_cursor: Option<StorePageCursor>,
    pub prev_cursor: Option<StorePageCursor>,
    pub high_water_revision: u64,
    pub query_fingerprint: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreSidebarDateCount {
    pub date: String,
    pub count: i64,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreSidebarTagCount {
    pub name: String,
    pub count: i64,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreSidebarProjection {
    pub schema_version: u32,
    pub memo_count: i64,
    pub date_counts: Vec<StoreSidebarDateCount>,
    pub tag_counts: Vec<StoreSidebarTagCount>,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoSnapshot {
    pub summary: StoreMemoSummary,
    pub body: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoHistoryRevision {
    pub revision: u64,
    pub created_at_ms: i64,
    pub content: String,
    pub record_id: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoHistoryPage {
    pub items: Vec<StoreMemoHistoryRevision>,
    pub next_cursor: Option<String>,
}

/// Wire form of [`lomo_core::InvalidationScope`]. Integer discriminants, not UTF-8 names.
#[data]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum StoreInvalidationScope {
    MemoList,
    Search,
    Trash,
    Pin,
    Tags,
    Stats,
    Reminder,
    Full,
}

impl From<lomo_core::InvalidationScope> for StoreInvalidationScope {
    fn from(scope: lomo_core::InvalidationScope) -> Self {
        match scope {
            lomo_core::InvalidationScope::MemoList => Self::MemoList,
            lomo_core::InvalidationScope::Search => Self::Search,
            lomo_core::InvalidationScope::Trash => Self::Trash,
            lomo_core::InvalidationScope::Pin => Self::Pin,
            lomo_core::InvalidationScope::Tags => Self::Tags,
            lomo_core::InvalidationScope::Stats => Self::Stats,
            lomo_core::InvalidationScope::Reminder => Self::Reminder,
            lomo_core::InvalidationScope::Full => Self::Full,
        }
    }
}

#[must_use]
pub fn scopes_to_ffi(scopes: Vec<lomo_core::InvalidationScope>) -> Vec<StoreInvalidationScope> {
    scopes
        .into_iter()
        .map(StoreInvalidationScope::from)
        .collect()
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoCommit {
    pub operation_id: String,
    pub memo_id: String,
    pub core_revision: u64,
    pub event_sequence: u64,
    pub content_revision: u64,
    pub file_fingerprint: String,
    pub scopes: Vec<StoreInvalidationScope>,
    pub idempotent_replay: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoDeletedMemo {
    pub memo_id: String,
    pub reminder_ids: Vec<String>,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreMemoBatchCommit {
    pub operation_id: String,
    pub deleted: Vec<StoreMemoDeletedMemo>,
    pub core_revision: u64,
    pub event_sequence: u64,
    pub scopes: Vec<StoreInvalidationScope>,
    pub idempotent_replay: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct StorePlannedAlarm {
    /// Deterministic occurrence identity (`{generation}\u{1f}{opaque_id}\u{1f}{trigger_ms}`).
    /// Platform scheduling/cancellation must key on this, not on a bare request-code hash.
    pub occurrence_id: String,
    pub opaque_id: String,
    pub memo_identity: String,
    pub trigger_at_utc_ms: i64,
    pub is_catch_up: bool,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreReminderPlan {
    pub alarms: Vec<StorePlannedAlarm>,
    /// Future alarms omitted because the rolling window is full; re-plan after a terminal
    /// occurrence event to refill the window.
    pub dropped_count: u32,
    /// Durable workspace generation (`WorkspaceGenerationId` hex) the plan was issued under.
    pub workspace_generation: String,
}

#[data]
#[derive(Clone, Debug)]
pub struct StoreRebuildResult {
    pub memos_indexed: u64,
    pub file_count: u64,
    pub attachment_count: u64,
    pub workspace_digest: String,
    pub store_digest: String,
    pub corrupt_lomo_isolated: u64,
    pub high_water_revision: u64,
    pub rewritten: bool,
}

pub fn summary_to_ffi(s: store::MemoSummary) -> StoreMemoSummary {
    StoreMemoSummary {
        memo_id: s.memo_id,
        source_path: s.source_path,
        time_part: s.time_part,
        file_fingerprint: s.file_fingerprint,
        updated_at_ms: s.updated_at_ms,
        created_at_ms: s.created_at_ms,
        has_todo: s.has_todo,
        has_url: s.has_url,
        has_attachment: s.has_attachment,
        is_pinned: s.is_pinned,
        is_trashed: s.is_trashed,
        body_preview: s.body_preview,
        content_revision: s.content_revision,
        rank: s.rank,
        tags: s.tags,
        image_urls: s.image_urls,
        reminders: s
            .reminders
            .into_iter()
            .map(crate::workspace_reminder_to_ffi)
            .collect(),
        is_pending: s.is_pending,
        backlink_count: s.backlink_count,
        char_count: s.char_count,
    }
}

pub fn encode_cursor(cursor: &PageCursor) -> String {
    let mut encoded = format!(
        "{}|{}|{}|{}|{}|{}|{}|{}",
        cursor.query_fingerprint,
        cursor
            .sort_rank_bits
            .map_or_else(|| "none".to_owned(), |rank| rank.to_string()),
        u8::from(cursor.sort_pinned),
        cursor.sort_primary_ms,
        cursor.sort_created_at_ms,
        cursor.sort_memo_id,
        cursor.high_water_revision,
        cursor.tokenizer_version
    );
    if let Some(position) = cursor.position {
        encoded.push('|');
        encoded.push_str(&position.ordinal.to_string());
        encoded.push('|');
        encoded.push_str(&position.total.to_string());
    }
    encoded
}

pub fn decode_cursor(encoded: &str) -> Result<PageCursor, EngineError> {
    let parts: Vec<&str> = encoded.split('|').collect();
    let (
        Some(query_fingerprint),
        Some(sort_rank),
        Some(sort_pinned),
        Some(sort_primary),
        Some(sort_created),
        Some(sort_memo_id),
        Some(high_water),
        Some(tokenizer_version),
    ) = (
        parts.first().copied(),
        parts.get(1).copied(),
        parts.get(2).copied(),
        parts.get(3).copied(),
        parts.get(4).copied(),
        parts.get(5).copied(),
        parts.get(6).copied(),
        parts.get(7).copied(),
    )
    else {
        return Err(EngineError::from(boundary_err(
            "invalid_page_cursor",
            "store page cursor encoding mismatch",
        )));
    };
    let position = match parts.get(8..) {
        Some([]) => None,
        Some([ordinal, total]) => Some(lomo_store::PagePosition {
            ordinal: parse_cursor_position(ordinal)?,
            total: parse_cursor_position(total)?,
        }),
        _ => {
            return Err(EngineError::from(boundary_err(
                "invalid_page_cursor",
                "store page cursor encoding mismatch",
            )));
        }
    };
    let sort_rank_bits = if sort_rank == "none" {
        None
    } else {
        Some(sort_rank.parse::<u64>().map_err(|_e| {
            EngineError::from(boundary_err(
                "invalid_page_cursor",
                "store page cursor rank is not u64 bits",
            ))
        })?)
    };
    let sort_pinned = match sort_pinned {
        "0" => false,
        "1" => true,
        _ => {
            return Err(EngineError::from(boundary_err(
                "invalid_page_cursor",
                "store page cursor pinned key is not 0 or 1",
            )));
        }
    };
    let sort_primary_ms = sort_primary.parse::<i64>().map_err(|_e| {
        EngineError::from(boundary_err(
            "invalid_page_cursor",
            "store page cursor primary sort key is not i64",
        ))
    })?;
    let sort_created_at_ms = sort_created.parse::<i64>().map_err(|_e| {
        EngineError::from(boundary_err(
            "invalid_page_cursor",
            "store page cursor created-at key is not i64",
        ))
    })?;
    let high_water = high_water.parse::<u64>().map_err(|_e| {
        EngineError::from(boundary_err(
            "invalid_page_cursor",
            "store page cursor high_water is not u64",
        ))
    })?;
    let tokenizer_version = tokenizer_version.parse::<u32>().map_err(|_e| {
        EngineError::from(boundary_err(
            "invalid_page_cursor",
            "store page cursor tokenizer_version is not u32",
        ))
    })?;
    Ok(PageCursor {
        query_fingerprint: query_fingerprint.to_owned(),
        sort_rank_bits,
        sort_pinned,
        sort_primary_ms,
        sort_created_at_ms,
        sort_memo_id: sort_memo_id.to_owned(),
        high_water_revision: high_water,
        tokenizer_version,
        position,
    })
}

fn parse_cursor_position(value: &str) -> Result<u64, EngineError> {
    value.parse().map_err(|_error| {
        EngineError::from(boundary_err(
            "invalid_page_cursor",
            "store page cursor position is not u64",
        ))
    })
}

pub fn ffi_query_start<'a>(
    cursor: Option<&'a PageCursor>,
    start_memo_id: Option<&'a str>,
    backward: bool,
) -> Result<MemoQueryStart<'a>, LomoError> {
    match (cursor, start_memo_id, backward) {
        (None, None, false) => Ok(MemoQueryStart::Head),
        (Some(cursor), None, false) => Ok(MemoQueryStart::After(cursor)),
        (Some(cursor), None, true) => Ok(MemoQueryStart::Before(cursor)),
        (None, Some(id), false) => Ok(MemoQueryStart::AtMemo(id)),
        _ => Err(boundary_err(
            "invalid_page_start",
            "page start must be exactly one of head, exclusive cursor, exclusive backward cursor, or memo identity",
        )),
    }
}

pub fn memo_page_to_ffi(page: store::MemoPage) -> StoreMemoPage {
    StoreMemoPage {
        items: page.items.into_iter().map(summary_to_ffi).collect(),
        next_cursor: page.next_cursor.map(|cursor| StorePageCursor {
            encoded: encode_cursor(&cursor),
        }),
        prev_cursor: page.prev_cursor.map(|cursor| StorePageCursor {
            encoded: encode_cursor(&cursor),
        }),
        items_before: page.items_before,
        items_after: page.items_after,
        high_water_revision: page.high_water_revision,
        query_fingerprint: page.query_fingerprint,
    }
}

fn gallery_row_to_ffi(row: store::GalleryRow) -> StoreGalleryItem {
    StoreGalleryItem {
        memo_id: row.memo_id,
        source_path: row.source_path,
        time_part: row.time_part,
        created_at_ms: row.created_at_ms,
        updated_at_ms: row.updated_at_ms,
        is_pinned: row.is_pinned,
        content_revision: row.content_revision,
        file_fingerprint: row.file_fingerprint,
        image_urls: row.image_urls,
        layout_band_id: row.layout_band_id,
        primary_image_geometry: row.primary_image_geometry.map(|geometry| {
            StoreGalleryImageGeometry {
                source_key: geometry.source_key,
                width: geometry.width,
                height: geometry.height,
                placeholder_argb: geometry.placeholder_argb,
                thumbhash: geometry.thumbhash,
            }
        }),
    }
}

pub fn gallery_page_to_ffi(page: store::GalleryPage) -> StoreGalleryPage {
    StoreGalleryPage {
        items: page.items.into_iter().map(gallery_row_to_ffi).collect(),
        next_cursor: page.next_cursor.map(|cursor| StorePageCursor {
            encoded: encode_cursor(&cursor),
        }),
        prev_cursor: page.prev_cursor.map(|cursor| StorePageCursor {
            encoded: encode_cursor(&cursor),
        }),
        high_water_revision: page.high_water_revision,
        query_fingerprint: page.query_fingerprint,
    }
}

/// Converts the wire query into the store query (single conversion point for count + page reads).
pub fn memo_query_from_ffi(query: StoreMemoQuery) -> (MemoQuery, Option<MemoQueryBoundary>) {
    let boundary = query.boundary.map(|boundary| MemoQueryBoundary {
        sort_pinned: boundary.is_pinned,
        sort_primary_ms: boundary.primary_sort_ms,
        sort_created_at_ms: boundary.created_at_ms,
        sort_memo_id: boundary.memo_id,
    });
    (
        MemoQuery {
            search_text: query.search_text,
            filters: memo_filters_from_ffi(query.filters),
            sort: memo_sort_from_ffi(query.sort),
        },
        boundary,
    )
}

pub fn memo_sort_from_ffi(sort: StoreMemoSort) -> MemoSort {
    MemoSort {
        seed: sort.seed,
        time_zone: sort.time_zone,
        field: match sort.field {
            StoreMemoSortField::CreatedAt => MemoSortField::CreatedAt,
            StoreMemoSortField::UpdatedAt => MemoSortField::UpdatedAt,
            StoreMemoSortField::ReviewMonth => MemoSortField::ReviewMonth,
            StoreMemoSortField::ReviewRandom => MemoSortField::ReviewRandom,
        },
        direction: match sort.direction {
            StoreSortDirection::Ascending => SortDirection::Ascending,
            StoreSortDirection::Descending => SortDirection::Descending,
        },
    }
}

fn boundary_err(code: &str, diagnostic: &str) -> LomoError {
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

pub fn memo_filters_from_ffi(filters: StoreMemoFilters) -> MemoFilters {
    MemoFilters {
        tag: filters.tag,
        tag_selection: if filters.tag_subtree {
            store::TagSelectionMode::Subtree
        } else {
            store::TagSelectionMode::Exact
        },
        date_from_inclusive_ms: filters.date_from_inclusive_ms,
        date_until_exclusive_ms: filters.date_until_exclusive_ms,
        has_todo: filters.has_todo,
        has_open_todo: None,
        has_attachment: filters.has_attachment,
        has_url: filters.has_url,
        pinned_only: filters.pinned_only,
        include_trash: filters.include_trash,
        trash_only: filters.trash_only,
    }
}

/// Wire entry for cached SAF document handles backed by `store.db::saf_doc_cache`.
#[data]
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SafDocCacheEntry {
    pub tree_uri: String,
    pub parent_doc_id: String,
    pub display_name: String,
    pub relative_path: String,
    pub document_id: String,
    pub size_bytes: u64,
    pub last_modified_ms: i64,
    pub updated_at_ms: i64,
}

/// A platform-observed logical path and readable image location.
#[data]
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MediaLocationEntry {
    pub relative_path: String,
    pub location: String,
}

/// An exact logical image path or a legacy basename request.
#[data]
pub struct MediaLocationLookup {
    pub path: String,
    pub basename: bool,
}

/// A provider-observed claim for one input within a media lookup page.
#[data]
pub struct MediaLocationClaim {
    pub request_index: u32,
    pub entry: MediaLocationEntry,
}

#[must_use]
pub fn saf_doc_cache_entry_to_ffi(entry: store::SafDocCacheEntry) -> SafDocCacheEntry {
    SafDocCacheEntry {
        tree_uri: entry.tree_uri,
        parent_doc_id: entry.parent_doc_id,
        display_name: entry.display_name,
        relative_path: entry.relative_path,
        document_id: entry.document_id,
        size_bytes: entry.size_bytes,
        last_modified_ms: entry.last_modified_ms,
        updated_at_ms: entry.updated_at_ms,
    }
}

#[must_use]
pub fn saf_doc_cache_entry_from_ffi(entry: SafDocCacheEntry) -> store::SafDocCacheEntry {
    store::SafDocCacheEntry {
        tree_uri: entry.tree_uri,
        parent_doc_id: entry.parent_doc_id,
        display_name: entry.display_name,
        relative_path: entry.relative_path,
        document_id: entry.document_id,
        size_bytes: entry.size_bytes,
        last_modified_ms: entry.last_modified_ms,
        updated_at_ms: entry.updated_at_ms,
    }
}
