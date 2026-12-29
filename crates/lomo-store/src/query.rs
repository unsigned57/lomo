//! `query_memos` + filters + keyset tie-breaker + hydration + stats.

use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;

use rusqlite::functions::FunctionFlags;
use rusqlite::types::Value;
use rusqlite::{Connection, OptionalExtension, Row, params, params_from_iter};

use lomo_core::PageSize;
use lomo_workspace::{decode_trash_record, trash_record_relative_path};

use crate::content_facts::fingerprint_content;
use crate::cursor::{PageCursor, PagePosition, fingerprint_query};
use crate::error::{conflict, corruption, from_sqlite, storage, validation};
use crate::schema::TOKENIZER_VERSION;
use crate::search::collector::{
    RankedDocKey, memo_review_hash, review_month, review_pivot, review_random_key,
    review_time_zone, rotate_review_hash, unrotate_review_hash,
};

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum TagSelectionMode {
    #[default]
    Exact,
    Subtree,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum MemoSortField {
    #[default]
    CreatedAt,
    UpdatedAt,
    ReviewMonth,
    ReviewRandom,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum SortDirection {
    Ascending,
    #[default]
    Descending,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MemoSort {
    pub field: MemoSortField,
    pub direction: SortDirection,
    pub seed: i64,
    pub time_zone: String,
}

impl Default for MemoSort {
    fn default() -> Self {
        Self {
            field: MemoSortField::default(),
            direction: SortDirection::default(),
            seed: 0,
            time_zone: "UTC".to_owned(),
        }
    }
}

impl MemoSort {
    pub(crate) const fn is_review(&self) -> bool {
        matches!(
            self.field,
            MemoSortField::ReviewMonth | MemoSortField::ReviewRandom
        )
    }

    pub(crate) fn fingerprint(&self) -> String {
        match (self.field, self.direction) {
            (MemoSortField::CreatedAt, SortDirection::Ascending) => "created_at:asc".to_owned(),
            (MemoSortField::CreatedAt, SortDirection::Descending) => "created_at:desc".to_owned(),
            (MemoSortField::UpdatedAt, SortDirection::Ascending) => "updated_at:asc".to_owned(),
            (MemoSortField::UpdatedAt, SortDirection::Descending) => "updated_at:desc".to_owned(),
            (MemoSortField::ReviewMonth, direction) => {
                format!(
                    "review_month:{direction:?}:{}:{}",
                    self.seed, self.time_zone
                )
            }
            (MemoSortField::ReviewRandom, direction) => {
                format!("review_random:v2:{direction:?}:{}", self.seed)
            }
        }
    }

    fn primary_value(&self, summary: &MemoSummary) -> Result<i64, lomo_core::LomoError> {
        match self.field {
            MemoSortField::CreatedAt => Ok(summary.created_at_ms),
            MemoSortField::UpdatedAt => Ok(summary.updated_at_ms),
            MemoSortField::ReviewMonth => {
                review_month(summary.created_at_ms, &review_time_zone(&self.time_zone)?)
            }
            MemoSortField::ReviewRandom => Ok(rotate_review_hash(
                memo_review_hash(&summary.memo_id),
                review_pivot(self.seed),
            )),
        }
    }

    fn secondary_value(&self, summary: &MemoSummary) -> i64 {
        if self.field == MemoSortField::ReviewMonth {
            review_random_key(&summary.memo_id, self.seed)
        } else {
            summary.created_at_ms
        }
    }

    const fn pinned_column(&self) -> &'static str {
        if self.is_review() {
            "CAST(0 AS INTEGER)"
        } else {
            "m.is_pinned"
        }
    }

    fn primary_column(&self) -> String {
        match self.field {
            MemoSortField::CreatedAt => "m.created_at_ms".to_owned(),
            MemoSortField::UpdatedAt => "m.updated_at_ms".to_owned(),
            MemoSortField::ReviewMonth => "lomo_review_month(m.created_at_ms)".to_owned(),
            MemoSortField::ReviewRandom => format!(
                "lomo_review_rotate(m.review_hash, {})",
                review_pivot(self.seed)
            ),
        }
    }

    fn secondary_column(&self) -> String {
        if self.field == MemoSortField::ReviewMonth {
            format!("lomo_review_key(m.memo_id, {})", self.seed)
        } else {
            "m.created_at_ms".to_owned()
        }
    }
}

fn register_review_functions(
    connection: &Connection,
    sort: &MemoSort,
) -> Result<(), lomo_core::LomoError> {
    if !sort.is_review() {
        return Ok(());
    }
    let flags = FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC;
    if sort.field == MemoSortField::ReviewRandom {
        // Validate the same public sort parameters even when the indexed path needs no zone.
        let _zone = review_time_zone(&sort.time_zone)?;
        return connection
            .create_scalar_function("lomo_review_rotate", 2, flags, |context| {
                Ok(rotate_review_hash(context.get(0)?, context.get(1)?))
            })
            .map_err(|error| from_sqlite(&error));
    }
    connection
        .create_scalar_function("lomo_review_key", 2, flags, |context| {
            let id = context.get::<String>(0)?;
            let seed = context.get::<i64>(1)?;
            Ok(review_random_key(&id, seed))
        })
        .map_err(|error| from_sqlite(&error))?;
    let zone = review_time_zone(&sort.time_zone)?;
    connection
        .create_scalar_function("lomo_review_month", 1, flags, move |context| {
            review_month(context.get::<i64>(0)?, &zone)
                .map_err(|error| rusqlite::Error::UserFunctionError(Box::new(error)))
        })
        .map_err(|error| from_sqlite(&error))?;
    Ok(())
}

/// Filters applied in the store query layer (parity with Room capabilities).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct MemoFilters {
    pub tag: Option<String>,
    pub tag_selection: TagSelectionMode,
    pub date_from_inclusive_ms: Option<i64>,
    pub date_until_exclusive_ms: Option<i64>,
    pub has_todo: Option<bool>,
    pub has_open_todo: Option<bool>,
    pub has_attachment: Option<bool>,
    pub has_url: Option<bool>,
    pub pinned_only: bool,
    pub include_trash: bool,
    pub trash_only: bool,
}

impl MemoFilters {
    #[must_use]
    pub fn fingerprint(&self) -> String {
        format!(
            "tag={:?}|tag_subtree={}|from={:?}|to={:?}|todo={:?}|open_todo={:?}|att={:?}|url={:?}|pin={}|trash={}|trash_only={}",
            self.tag,
            matches!(self.tag_selection, TagSelectionMode::Subtree),
            self.date_from_inclusive_ms,
            self.date_until_exclusive_ms,
            self.has_todo,
            self.has_open_todo,
            self.has_attachment,
            self.has_url,
            self.pinned_only,
            self.include_trash,
            self.trash_only
        )
    }
}

/// Query request for bounded memo pages.
#[derive(Debug, Clone)]
pub struct MemoQuery {
    pub search_text: Option<String>,
    pub filters: MemoFilters,
    pub sort: MemoSort,
}

impl MemoQuery {
    /// Whether evaluating this query requires an aligned search index.
    #[must_use]
    pub fn has_search_text(&self) -> bool {
        self.search_text
            .as_deref()
            .is_some_and(|text| !text.trim().is_empty())
    }
}

/// Inclusive ordering bound used to freeze a candidate window.
///
/// For example, a Daily Review session can retain this tuple without materializing all memo ids.
/// The tuple is the same one used by keyset cursors, so the boundary and cursor share one ordering
/// law.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MemoQueryBoundary {
    pub sort_pinned: bool,
    pub sort_primary_ms: i64,
    pub sort_created_at_ms: i64,
    pub sort_memo_id: String,
}

impl MemoQueryBoundary {
    pub(crate) fn validate(&self) -> Result<(), lomo_core::LomoError> {
        if self.sort_memo_id.trim().is_empty() || self.sort_memo_id.len() > 512 {
            return Err(validation(
                "invalid_query_boundary",
                "query boundary memo id must be non-empty and bounded",
            ));
        }
        Ok(())
    }

    pub(crate) fn fingerprint(&self) -> String {
        format!(
            "pin={}|primary={}|created={}|id={}",
            self.sort_pinned, self.sort_primary_ms, self.sort_created_at_ms, self.sort_memo_id
        )
    }
}

/// One memo row projection for list UI (no full body).
#[derive(Debug, Clone, PartialEq)]
#[expect(
    clippy::struct_excessive_bools,
    reason = "memo flags are independent domain bits"
)]
pub struct MemoSummary {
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
    /// Durable + content-projected tags for list/sidebar surfaces.
    pub tags: Vec<String>,
    /// Distinct visible sources with an unambiguous link to this entry.
    pub backlink_count: u32,
    /// Non-audio attachment relative paths (gallery/image surfaces).
    pub image_urls: Vec<String>,
    pub reminders: Vec<lomo_workspace::ReminderReference>,
    /// Row was published by a begun create whose durable commit has not landed yet.
    pub is_pending: bool,
    /// Full-document character count materialized at rebuild (UTF-16 code units).
    pub char_count: i64,
}

/// Bounded page result.
#[derive(Debug, Clone, PartialEq)]
pub struct MemoPage {
    pub items: Vec<MemoSummary>,
    pub next_cursor: Option<PageCursor>,
    pub prev_cursor: Option<PageCursor>,
    /// Count of query rows that sort strictly ahead of the first item (0 when the page is empty
    /// at head, or the full query count when an exclusive-after page is past the last row).
    pub items_before: u64,
    /// Count of query rows that sort strictly after the last item.
    pub items_after: u64,
    pub high_water_revision: u64,
    pub query_fingerprint: String,
}

/// Memo summaries and exclusive continuations for a client retaining a sliding window.
pub struct MemoCursorWindow {
    pub items: Vec<MemoSummary>,
    pub next_cursor: Option<PageCursor>,
    pub prev_cursor: Option<PageCursor>,
}

/// Bounded-window side evidence for a refresh merge.
///
/// The known ids that still match the query but rank strictly outside the
/// reply window — `above` sorts before its head bound, `below` after its
/// tail bound, and both are in live query order.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct MemoWindowSides {
    pub above: Vec<String>,
    pub below: Vec<String>,
}

/// Where a bounded memo page begins in the current query order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MemoQueryStart<'a> {
    /// First row of the current query.
    Head,
    /// Exclusive keyset continuation after this publication-coupled cursor.
    After(&'a PageCursor),
    /// Exclusive keyset continuation before this publication-coupled cursor (prepend).
    Before(&'a PageCursor),
    /// Inclusive start at this memo identity, resolved against the current revision.
    AtMemo(&'a str),
}

/// Aggregate stats projection.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StoreStats {
    pub memo_count: i64,
    pub pinned_count: i64,
    pub trashed_count: i64,
    pub tag_count: i64,
}

pub const SIDEBAR_PROJECTION_SCHEMA: u32 = 1;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SidebarDateCount {
    pub date: String,
    pub count: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SidebarTagCount {
    pub name: String,
    pub count: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SidebarProjection {
    pub schema_version: u32,
    pub memo_count: i64,
    pub date_counts: Vec<SidebarDateCount>,
    pub tag_counts: Vec<SidebarTagCount>,
}

/// Executes a bounded memo query with optional `FTS` and filters.
///
/// # Errors
///
/// - `stale_cursor` when the cursor does not match query fingerprint / high-water / tokenizer.
/// - `resource_limit` / validation for empty or invalid page sizes (delegates to `PageSize`).
/// - storage errors from `SQLite`.
pub fn query_memos(
    connection: &Connection,
    query: &MemoQuery,
    cursor: Option<&PageCursor>,
    page_size: PageSize,
    high_water_revision: u64,
) -> Result<MemoPage, lomo_core::LomoError> {
    query_memos_with_boundary(
        connection,
        query,
        None,
        cursor,
        page_size,
        high_water_revision,
    )
}

/// Executes a bounded memo query with an inclusive ordering boundary.
///
/// # Errors
///
/// Returns validation for an invalid boundary or page size, `stale_cursor` for a cursor from a
/// different query snapshot, and storage/corruption errors from the projection database.
pub fn query_memos_with_boundary(
    connection: &Connection,
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    cursor: Option<&PageCursor>,
    page_size: PageSize,
    high_water_revision: u64,
) -> Result<MemoPage, lomo_core::LomoError> {
    let start = cursor.map_or(MemoQueryStart::Head, MemoQueryStart::After);
    query_memos_starting_at(
        connection,
        query,
        boundary,
        start,
        page_size,
        high_water_revision,
    )
}

/// Executes a bounded memo query from an explicit start in the current query order.
///
/// Exclusive After/Before cursors stay coupled to one publication. `AtMemo` resolves the identity
/// against the current revision and starts inclusively there; a missing or filtered-out identity
/// falls back to [`MemoQueryStart::Head`].
///
/// # Errors
///
/// Returns validation for an invalid boundary or page size, `stale_cursor` for a cursor from a
/// different query snapshot, and storage/corruption errors from the projection database.
pub fn query_memos_starting_at(
    connection: &Connection,
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    start: MemoQueryStart<'_>,
    page_size: PageSize,
    high_water_revision: u64,
) -> Result<MemoPage, lomo_core::LomoError> {
    reject_search_text(query)?;
    if let Some(boundary) = boundary {
        boundary.validate()?;
    }
    register_review_functions(connection, &query.sort)?;
    let query_fingerprint = fingerprint_for(query, boundary);
    let resolved = resolve_start(
        connection,
        query,
        boundary,
        start,
        &query_fingerprint,
        high_water_revision,
    )?;
    if matches!(resolved.kind, ResolvedKind::After | ResolvedKind::Before)
        && resolved
            .cursor
            .as_ref()
            .is_none_or(|cursor| cursor.position.is_none())
    {
        return Err(validation(
            "invalid_page_cursor",
            "positional pagination requires a row position",
        ));
    }
    let mut items = query_summary_items(
        connection,
        query,
        boundary,
        &resolved,
        i64::from(page_size.get()),
    )?;

    attach_page_metadata(connection, &mut items)?;
    let (items_before, items_after) =
        positioned_page_ranks(connection, query, boundary, &resolved, &items, page_size)?;
    query_memo_page_tail(
        items,
        items_before,
        items_after,
        &query.sort,
        query_fingerprint,
        high_water_revision,
    )
}

pub fn query_memo_page_tail(
    items: Vec<MemoSummary>,
    items_before: u64,
    items_after: u64,
    sort: &MemoSort,
    query_fingerprint: String,
    high_water_revision: u64,
) -> Result<MemoPage, lomo_core::LomoError> {
    let overflow = || corruption("inconsistent_page_rank", "query page counters overflow");
    let end = items_before
        .checked_add(items.len() as u64)
        .ok_or_else(overflow)?;
    let total = end.checked_add(items_after).ok_or_else(overflow)?;
    let positioned_cursor = |memo, ordinal| {
        let mut cursor =
            page_cursor_for(memo, sort, query_fingerprint.clone(), high_water_revision)?;
        cursor.position = Some(PagePosition { ordinal, total });
        Ok(cursor)
    };
    let prev_cursor = items
        .first()
        .filter(|_| items_before > 0)
        .map(|first| positioned_cursor(first, items_before))
        .transpose()?;
    let next_cursor = items
        .last()
        .filter(|_| items_after > 0)
        .map(|last| positioned_cursor(last, end - 1))
        .transpose()?;

    Ok(MemoPage {
        items,
        next_cursor,
        prev_cursor,
        items_before,
        items_after,
        high_water_revision,
        query_fingerprint,
    })
}

pub fn query_memo_walk_page(
    connection: &Connection,
    query: &MemoQuery,
    cursor: Option<&PageCursor>,
    page_size: PageSize,
    revision: u64,
) -> Result<(Vec<MemoSummary>, Option<PageCursor>), lomo_core::LomoError> {
    reject_search_text(query)?;
    register_review_functions(connection, &query.sort)?;
    let fingerprint = fingerprint_for(query, None);
    let start = cursor.map_or(MemoQueryStart::Head, MemoQueryStart::After);
    let resolved = resolve_start(connection, query, None, start, &fingerprint, revision)?;
    let limit = i64::from(page_size.get());
    let mut items = query_summary_items(connection, query, None, &resolved, limit + 1)?;
    let next_cursor = if items.len()
        > usize::try_from(limit)
            .map_err(|error| validation("invalid_page_size", &error.to_string()))?
    {
        let _lookahead = items.pop();
        let last = items
            .last()
            .ok_or_else(|| corruption("invalid_memo_walk", "lookahead without a page"))?;
        Some(page_cursor_for(last, &query.sort, fingerprint, revision)?)
    } else {
        None
    };
    attach_page_metadata(connection, &mut items)?;
    Ok((items, next_cursor))
}

/// Hydrates full SQLite `MemoSummary` projections for an ordered page of Tantivy `RankedDocKey`s.
pub fn hydrate_summaries_in_order(
    connection: &Connection,
    ranked: &[RankedDocKey],
    has_query: bool,
) -> Result<Vec<MemoSummary>, lomo_core::LomoError> {
    if ranked.is_empty() {
        return Ok(Vec::new());
    }
    let memo_ids: Vec<&str> = ranked.iter().map(|key| key.memo_id.as_str()).collect();
    let ids_json = serde_json::to_string(&memo_ids).map_err(|error| {
        corruption(
            "invalid_memo_id_batch",
            &format!("cannot encode Tantivy memo id batch: {error}"),
        )
    })?;
    let mut statement = connection
        .prepare(
            "SELECT m.memo_id, m.source_path, m.file_fingerprint, m.updated_at_ms, m.created_at_ms, \
             m.has_todo, m.has_url, m.has_attachment, \
             m.is_pinned, m.is_trashed, \
             m.body_preview, m.content_revision, NULL AS rank, m.reminders_json, \
             m.pending_operation_id IS NOT NULL, m.char_count, m.time_part, m.image_urls_json \
             FROM memo m \
             WHERE m.memo_id IN (SELECT value FROM json_each(?1))",
        )
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map(params![ids_json], |row| Ok(memo_summary_from_row(row)))
        .map_err(|error| from_sqlite(&error))?;
    let mut by_id: BTreeMap<String, MemoSummary> = BTreeMap::new();
    for row in rows {
        let summary = row.map_err(|error| from_sqlite(&error))??;
        let _prev = by_id.insert(summary.memo_id.clone(), summary);
    }

    let mut ordered = Vec::with_capacity(ranked.len());
    for key in ranked {
        let mut summary = by_id.remove(&key.memo_id).ok_or_else(|| {
            conflict(
                "stale_snapshot",
                "search result disappeared from aligned SQLite snapshot",
            )
        })?;
        summary.rank = if has_query { key.rank } else { None };
        ordered.push(summary);
    }
    attach_page_metadata(connection, &mut ordered)?;
    Ok(ordered)
}

fn query_summary_items(
    connection: &Connection,
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    resolved: &ResolvedStart,
    limit: i64,
) -> Result<Vec<MemoSummary>, lomo_core::LomoError> {
    if let Some(cursor) = resolved.cursor.as_ref() {
        let _rank = cursor.validated_sort_rank(false)?;
    }

    if query.sort.field == MemoSortField::ReviewRandom
        && boundary.is_none()
        && (!query.filters.include_trash || query.filters.trash_only)
    {
        return query_review_ring(connection, query, resolved, limit);
    }
    let sql = build_sql(
        query,
        boundary,
        resolved
            .cursor
            .as_ref()
            .map(|cursor| (cursor, resolved.bound)),
        resolved.invert,
    )?;
    let bindings = bind_query(query, boundary, resolved.cursor.as_ref(), Some(limit));
    let mut items = read_summary_items(connection, &sql, &bindings)?;
    if resolved.invert {
        items.reverse();
    }
    Ok(items)
}

fn read_summary_items(
    connection: &Connection,
    sql: &str,
    bindings: &[Value],
) -> Result<Vec<MemoSummary>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare(sql)
        .map_err(|error| from_sqlite(&error))?;
    let mut rows = statement
        .query(params_from_iter(bindings))
        .map_err(|error| from_sqlite(&error))?;
    let mut items = Vec::new();
    while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
        items.push(memo_summary_from_row(row)?);
    }
    Ok(items)
}

fn query_review_ring(
    connection: &Connection,
    query: &MemoQuery,
    resolved: &ResolvedStart,
    limit: i64,
) -> Result<Vec<MemoSummary>, lomo_core::LomoError> {
    let pivot = review_pivot(query.sort.seed);
    let ascending = matches!(query.sort.direction, SortDirection::Ascending) ^ resolved.invert;
    let direction = if ascending { "ASC" } else { "DESC" };
    let cursor = resolved
        .cursor
        .as_ref()
        .map(|cursor| (cursor, unrotate_review_hash(cursor.sort_primary_ms, pivot)));
    let first_range = usize::from(cursor.is_some_and(|(_, hash)| (hash >= pivot) != ascending));
    let mut items = Vec::new();
    for (index, at_or_above) in [ascending, !ascending]
        .into_iter()
        .enumerate()
        .skip(first_range)
    {
        let loaded = i64::try_from(items.len())
            .map_err(|error| corruption("page_len_overflow", &error.to_string()))?;
        let remaining = limit - loaded;
        if remaining == 0 {
            break;
        }
        let mut clauses = filter_clauses(&query.filters)?;
        let mut bindings = bind_query(query, None, None, None);
        bindings.push(Value::Integer(pivot));
        let range_cmp = if at_or_above { ">=" } else { "<" };
        clauses.push(format!("m.review_hash {range_cmp} ?{}", bindings.len()));
        if index == first_range
            && let Some((cursor, hash)) = cursor
        {
            let cmp = match (ascending, resolved.bound) {
                (true, CursorBound::InclusiveAfter) => ">=",
                (true, _) => ">",
                (false, CursorBound::InclusiveAfter) => "<=",
                (false, _) => "<",
            };
            let first = bindings.len() + 1;
            let second = first + 1;
            let third = second + 1;
            clauses.push(format!(
                "(m.review_hash, m.created_at_ms, m.memo_id) {cmp} (?{first}, ?{second}, ?{third})"
            ));
            bindings.extend([
                Value::Integer(hash),
                Value::Integer(cursor.sort_created_at_ms),
                Value::Text(cursor.sort_memo_id.clone()),
            ]);
        }
        bindings.push(Value::Integer(remaining));
        let sql = format!(
            "SELECT {MEMO_SUMMARY_COLUMNS} FROM memo m WHERE {}
             ORDER BY m.review_hash {direction}, m.created_at_ms {direction}, m.memo_id {direction}
             LIMIT ?{}",
            clauses.join(" AND "),
            bindings.len(),
        );
        items.extend(read_summary_items(connection, &sql, &bindings)?);
    }
    if resolved.invert {
        items.reverse();
    }
    Ok(items)
}

#[derive(Clone, Copy)]
enum CursorBound {
    ExclusiveAfter,
    ExclusiveBefore,
    InclusiveAfter,
}

#[derive(Clone, Copy)]
enum ResolvedKind {
    Head,
    After,
    Before,
    AtMemo,
}

struct ResolvedStart {
    cursor: Option<PageCursor>,
    bound: CursorBound,
    invert: bool,
    kind: ResolvedKind,
}

fn reject_search_text(query: &MemoQuery) -> Result<(), lomo_core::LomoError> {
    if query
        .search_text
        .as_deref()
        .is_some_and(|text| !text.trim().is_empty())
    {
        return Err(validation(
            "search_requires_store",
            "search_text queries must run through Store or StoreReader",
        ));
    }
    Ok(())
}

fn fingerprint_for(query: &MemoQuery, boundary: Option<&MemoQueryBoundary>) -> String {
    let filter_fp = format!(
        "position-v2|{}|sort={}|boundary={}",
        query.filters.fingerprint(),
        query.sort.fingerprint(),
        boundary.map_or_else(|| "none".to_owned(), MemoQueryBoundary::fingerprint)
    );
    fingerprint_query(None, &filter_fp, TOKENIZER_VERSION)
}

pub fn page_cursor_for(
    summary: &MemoSummary,
    sort: &MemoSort,
    query_fingerprint: String,
    high_water_revision: u64,
) -> Result<PageCursor, lomo_core::LomoError> {
    Ok(PageCursor::new(
        query_fingerprint,
        summary.rank,
        summary.is_pinned && !sort.is_review(),
        sort.primary_value(summary)?,
        sort.secondary_value(summary),
        summary.memo_id.clone(),
        high_water_revision,
    ))
}

fn resolve_start(
    connection: &Connection,
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    start: MemoQueryStart<'_>,
    query_fingerprint: &str,
    high_water_revision: u64,
) -> Result<ResolvedStart, lomo_core::LomoError> {
    match start {
        MemoQueryStart::Head => Ok(ResolvedStart {
            cursor: None,
            bound: CursorBound::ExclusiveAfter,
            invert: false,
            kind: ResolvedKind::Head,
        }),
        MemoQueryStart::After(cursor) => {
            cursor.validate_against(query_fingerprint, high_water_revision)?;
            Ok(ResolvedStart {
                cursor: Some(cursor.clone()),
                bound: CursorBound::ExclusiveAfter,
                invert: false,
                kind: ResolvedKind::After,
            })
        }
        MemoQueryStart::Before(cursor) => {
            cursor.validate_against(query_fingerprint, high_water_revision)?;
            Ok(ResolvedStart {
                cursor: Some(cursor.clone()),
                bound: CursorBound::ExclusiveBefore,
                invert: true,
                kind: ResolvedKind::Before,
            })
        }
        MemoQueryStart::AtMemo(memo_id) => {
            let Some(summary) = start_summary(connection, query, boundary, memo_id)? else {
                return Ok(ResolvedStart {
                    cursor: None,
                    bound: CursorBound::ExclusiveAfter,
                    invert: false,
                    kind: ResolvedKind::Head,
                });
            };
            Ok(ResolvedStart {
                cursor: Some(page_cursor_for(
                    &summary,
                    &query.sort,
                    query_fingerprint.to_owned(),
                    high_water_revision,
                )?),
                bound: CursorBound::InclusiveAfter,
                invert: false,
                kind: ResolvedKind::AtMemo,
            })
        }
    }
}

fn start_summary(
    connection: &Connection,
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    memo_id: &str,
) -> Result<Option<MemoSummary>, lomo_core::LomoError> {
    let PredicateSql {
        where_sql,
        first_cursor_index,
    } = predicate_sql(query, boundary, None)?;
    let memo_idx = first_cursor_index;
    let sql = format!(
        "SELECT m.memo_id, m.source_path, m.file_fingerprint, m.updated_at_ms, m.created_at_ms, \
         m.has_todo, m.has_url, m.has_attachment, \
         m.is_pinned, m.is_trashed, \
         m.body_preview, m.content_revision, NULL AS rank, m.reminders_json, \
         m.pending_operation_id IS NOT NULL, m.char_count, m.time_part, m.image_urls_json \
         FROM memo m \
         WHERE {where_sql} AND m.memo_id = ?{memo_idx} \
         LIMIT 1"
    );
    let mut statement = connection.prepare(&sql).map_err(|err| from_sqlite(&err))?;
    let mut bindings = bind_query(query, boundary, None, None);
    bindings.push(Value::Text(memo_id.to_owned()));
    let mut rows = statement
        .query(params_from_iter(bindings.iter()))
        .map_err(|err| from_sqlite(&err))?;
    let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? else {
        return Ok(None);
    };
    Ok(Some(memo_summary_from_row(row)?))
}

fn bind_query(
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    cursor: Option<&PageCursor>,
    limit: Option<i64>,
) -> Vec<Value> {
    let mut bindings = Vec::new();
    if let Some(tag) = query.filters.tag.as_deref() {
        bindings.push(Value::Text(tag.to_owned()));
    }
    if let Some(boundary) = boundary {
        bindings.push(Value::Integer(i64::from(boundary.sort_pinned)));
        bindings.push(Value::Integer(boundary.sort_primary_ms));
        bindings.push(Value::Integer(boundary.sort_created_at_ms));
        bindings.push(Value::Text(boundary.sort_memo_id.clone()));
    }
    if let Some(cursor) = cursor {
        bindings.push(Value::Integer(i64::from(cursor.sort_pinned)));
        bindings.push(Value::Integer(cursor.sort_primary_ms));
        bindings.push(Value::Integer(cursor.sort_created_at_ms));
        bindings.push(Value::Text(cursor.sort_memo_id.clone()));
    }
    if let Some(limit) = limit {
        bindings.push(Value::Integer(limit));
    }
    bindings
}

fn positioned_page_ranks(
    connection: &Connection,
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    start: &ResolvedStart,
    items: &[MemoSummary],
    page_size: PageSize,
) -> Result<(u64, u64), lomo_core::LomoError> {
    let count = items.len() as u64;
    if matches!(start.kind, ResolvedKind::After | ResolvedKind::Before) {
        let position = start
            .cursor
            .as_ref()
            .and_then(|cursor| cursor.position)
            .ok_or_else(|| {
                validation(
                    "invalid_page_cursor",
                    "positional pagination requires a row position",
                )
            })?;
        return position.continuation_ranks(
            matches!(start.kind, ResolvedKind::Before),
            count,
            u64::from(page_size.get()),
        );
    }

    let total = count_rows(connection, query, boundary, None)?;
    let before = match (start.kind, items.first()) {
        (ResolvedKind::AtMemo, Some(first)) => count_rows(
            connection,
            query,
            boundary,
            Some((first, CursorBound::ExclusiveBefore)),
        )?,
        _ => 0,
    };
    let after = total
        .checked_sub(before)
        .and_then(|rest| rest.checked_sub(count))
        .ok_or_else(|| {
            corruption(
                "inconsistent_page_rank",
                "page rank exceeded the query count",
            )
        })?;
    Ok((before, after))
}

fn count_rows(
    connection: &Connection,
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    rank_of: Option<(&MemoSummary, CursorBound)>,
) -> Result<u64, lomo_core::LomoError> {
    if boundary.is_none()
        && rank_of.is_none()
        && let Some(count) = materialized_memo_count(connection, &query.filters)?
    {
        return Ok(count);
    }
    let cursor = rank_of
        .map(|(summary, bound)| {
            page_cursor_for(summary, &query.sort, String::new(), 0).map(|cursor| (cursor, bound))
        })
        .transpose()?;
    let PredicateSql { where_sql, .. } =
        predicate_sql(query, boundary, rank_of.map(|(_, bound)| bound))?;
    let sql = format!("SELECT COUNT(*) FROM memo m WHERE {where_sql}");
    let mut statement = connection.prepare(&sql).map_err(|err| from_sqlite(&err))?;
    let bindings = bind_query(
        query,
        boundary,
        cursor.as_ref().map(|(cursor, _)| cursor),
        None,
    );
    let count: i64 = statement
        .query_row(params_from_iter(bindings.iter()), |row| row.get(0))
        .map_err(|err| from_sqlite(&err))?;
    u64::try_from(count).map_err(|_overflow| {
        corruption(
            "negative_query_count",
            "SQLite returned a negative row count for a COUNT query",
        )
    })
}

fn materialized_memo_count(
    connection: &Connection,
    filters: &MemoFilters,
) -> Result<Option<u64>, lomo_core::LomoError> {
    let mut remaining = filters.clone();
    remaining.include_trash = false;
    remaining.trash_only = false;
    // Subtree matching can overlap among multiple tags on the same memo.
    let tag = if remaining.tag_selection == TagSelectionMode::Exact {
        remaining.tag.take()
    } else {
        None
    };
    if remaining != MemoFilters::default() {
        return Ok(None);
    }
    let (active, trashed) = if let Some(tag) = tag {
        let _validated_filters = filter_clauses(filters)?;
        let counts = connection
            .query_row(
                "SELECT active_count, trashed_count FROM tag_stats JOIN tag ON tag.id = tag_stats.tag_id
                 WHERE name = ?1",
                params![tag],
                |row| Ok((row.get::<_, i64>(0)?, row.get::<_, i64>(1)?)),
            )
            .optional()
            .map_err(|error| from_sqlite(&error))?;
        let Some(counts) = counts else {
            // A tag with zero linked memos has no materialized count row.
            return Ok(Some(0));
        };
        counts
    } else {
        let stats = query_stats(connection)?;
        (stats.memo_count - stats.trashed_count, stats.trashed_count)
    };
    let count = if filters.trash_only {
        trashed
    } else if filters.include_trash {
        active + trashed
    } else {
        active
    };
    u64::try_from(count)
        .map(Some)
        .map_err(|_overflow| corruption("invalid_memo_count", "negative aggregate count"))
}

fn memo_summary_from_row(row: &Row<'_>) -> Result<MemoSummary, lomo_core::LomoError> {
    let content_revision = row.get::<_, i64>(11).map_err(|err| from_sqlite(&err))?;
    Ok(MemoSummary {
        memo_id: row.get(0).map_err(|err| from_sqlite(&err))?,
        source_path: row.get(1).map_err(|err| from_sqlite(&err))?,
        file_fingerprint: row.get(2).map_err(|err| from_sqlite(&err))?,
        updated_at_ms: row.get(3).map_err(|err| from_sqlite(&err))?,
        created_at_ms: row.get(4).map_err(|err| from_sqlite(&err))?,
        has_todo: row.get::<_, i64>(5).map_err(|err| from_sqlite(&err))? != 0,
        has_url: row.get::<_, i64>(6).map_err(|err| from_sqlite(&err))? != 0,
        has_attachment: row.get::<_, i64>(7).map_err(|err| from_sqlite(&err))? != 0,
        is_pinned: row.get::<_, i64>(8).map_err(|err| from_sqlite(&err))? != 0,
        is_trashed: row.get::<_, i64>(9).map_err(|err| from_sqlite(&err))? != 0,
        body_preview: row.get(10).map_err(|err| from_sqlite(&err))?,
        content_revision: u64::try_from(content_revision).map_err(|_overflow| {
            validation("invalid_content_revision", "content_revision out of u64")
        })?,
        rank: row
            .get::<_, Option<f64>>(12)
            .map_err(|err| from_sqlite(&err))?,
        tags: Vec::new(),
        backlink_count: 0,
        image_urls: serde_json::from_str(
            &row.get::<_, String>(17).map_err(|err| from_sqlite(&err))?,
        )
        .map_err(|error| corruption("invalid_image_urls_projection", &error.to_string()))?,
        reminders: serde_json::from_str(
            &row.get::<_, String>(13).map_err(|err| from_sqlite(&err))?,
        )
        .map_err(|error| corruption("invalid_reminder_projection", &error.to_string()))?,
        is_pending: row.get::<_, i64>(14).map_err(|err| from_sqlite(&err))? != 0,
        char_count: row.get(15).map_err(|err| from_sqlite(&err))?,
        time_part: row.get(16).map_err(|err| from_sqlite(&err))?,
    })
}

const MEMO_SUMMARY_COLUMNS: &str =
    "m.memo_id, m.source_path, m.file_fingerprint, m.updated_at_ms, m.created_at_ms,
     m.has_todo, m.has_url, m.has_attachment, m.is_pinned, m.is_trashed,
     m.body_preview, m.content_revision, NULL AS rank, m.reminders_json,
     m.pending_operation_id IS NOT NULL, m.char_count, m.time_part, m.image_urls_json";

fn build_sql(
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    cursor: Option<(&PageCursor, CursorBound)>,
    invert: bool,
) -> Result<String, lomo_core::LomoError> {
    let bound = cursor.map(|(_, bound)| bound);
    let PredicateSql {
        where_sql,
        first_cursor_index,
    } = predicate_sql(query, boundary, bound)?;

    let cursor_binding_count = if bound.is_some() { 4 } else { 0 };
    let limit_idx = first_cursor_index + cursor_binding_count;
    let order_sql = order_sql(&query.sort, invert);

    if query.sort.field == MemoSortField::ReviewMonth {
        let ascending = (query.sort.direction == SortDirection::Ascending) ^ invert;
        let (direction, aggregate, limit_op, sign, seek_op) = if ascending {
            ("ASC", "MAX", "<=", "+", ">=")
        } else {
            ("DESC", "MIN", ">=", "-", "<=")
        };
        let seek = if let Some((cursor, _)) = cursor {
            let time = month_seek_bound(cursor, ascending)?;
            format!("m.created_at_ms {seek_op} {time} AND ")
        } else {
            String::new()
        };
        // Find enough eligible rows in indexed time order. An unseen row beyond the
        // last sampled instant by more than a whole local month cannot precede any
        // sampled row. Retain the full boundary month, including offset transitions,
        // then apply the original month, seeded shuffle and identity order unchanged.
        let span = 2 * review_month_radius_ms();
        return Ok(format!(
            "WITH sample AS (SELECT m.created_at_ms FROM memo m INDEXED BY idx_memo_created
               WHERE {seek}{where_sql} ORDER BY m.created_at_ms {direction} LIMIT ?{limit_idx})
             SELECT {MEMO_SUMMARY_COLUMNS} FROM memo m INDEXED BY idx_memo_created
               WHERE {seek}m.created_at_ms {limit_op}
                 (SELECT {aggregate}(created_at_ms) {sign} {span} FROM sample)
               AND {where_sql} ORDER BY {order_sql} LIMIT ?{limit_idx}"
        ));
    }

    Ok(format!(
        "SELECT {MEMO_SUMMARY_COLUMNS} \
         FROM memo m \
         WHERE {where_sql} \
         ORDER BY {order_sql} \
         LIMIT ?{limit_idx}"
    ))
}

// Midnight UTC on day 16 is within 16 days of every civil instant in the
// month. Include the largest supported UTC offset on both sides of that point.
fn review_month_radius_ms() -> i64 {
    let seconds = 16 * 24 * 60 * 60;
    (seconds + i64::from(jiff::tz::Offset::MAX.seconds())) * 1000
}

fn month_seek_bound(cursor: &PageCursor, ascending: bool) -> Result<i64, lomo_core::LomoError> {
    fn invalid_month(reason: impl std::fmt::Display) -> lomo_core::LomoError {
        validation(
            "invalid_page_cursor",
            &format!("invalid review month: {reason}"),
        )
    }
    let index = cursor
        .sort_primary_ms
        .checked_sub(1)
        .ok_or_else(|| invalid_month("index underflow"))?;
    let year = i16::try_from(index.div_euclid(12)).map_err(invalid_month)?;
    let month = i8::try_from(index.rem_euclid(12) + 1).map_err(invalid_month)?;
    let middle = jiff::civil::Date::new(year, month, 16)
        .and_then(|day| day.to_zoned_datetime(jiff::tz::TimeZone::UTC))
        .map_err(invalid_month)?
        .timestamp()
        .as_millisecond();
    let radius = review_month_radius_ms();
    Ok(if ascending {
        middle - radius
    } else {
        middle + radius
    })
}

/// Shared row predicate for non-search `query_memos` and `query_count`.
struct PredicateSql {
    where_sql: String,
    /// Bind index where cursor bindings start (and where `LIMIT` goes when no cursor is bound).
    first_cursor_index: usize,
}

fn predicate_sql(
    query: &MemoQuery,
    boundary: Option<&MemoQueryBoundary>,
    cursor: Option<CursorBound>,
) -> Result<PredicateSql, lomo_core::LomoError> {
    let f = &query.filters;
    let mut where_clauses = filter_clauses(f)?;

    let first_dynamic_index = if f.tag.is_some() { 2 } else { 1 };
    if boundary.is_some() {
        where_clauses.push(boundary_predicate(&query.sort, first_dynamic_index));
    }
    let first_cursor_index = first_dynamic_index + usize::from(boundary.is_some()) * 4;
    if let Some(bound) = cursor {
        where_clauses.push(cursor_predicate(&query.sort, first_cursor_index, bound));
    }

    let where_sql = if where_clauses.is_empty() {
        "1=1".to_owned()
    } else {
        where_clauses.join(" AND ")
    };

    Ok(PredicateSql {
        where_sql,
        first_cursor_index,
    })
}

fn filter_clauses(filters: &MemoFilters) -> Result<Vec<String>, lomo_core::LomoError> {
    let mut clauses = Vec::new();
    if filters.trash_only {
        clauses.push("m.is_trashed = 1".to_owned());
    } else if !filters.include_trash {
        clauses.push("m.is_trashed = 0".to_owned());
    }
    if filters.pinned_only {
        clauses.push("m.is_pinned = 1".to_owned());
    }
    push_boolean_clause(&mut clauses, "m.has_todo", filters.has_todo);
    push_boolean_clause(&mut clauses, "m.has_open_todo", filters.has_open_todo);
    push_boolean_clause(&mut clauses, "m.has_attachment", filters.has_attachment);
    push_boolean_clause(&mut clauses, "m.has_url", filters.has_url);
    if let Some(from) = filters.date_from_inclusive_ms {
        clauses.push(format!("m.created_at_ms >= {from}"));
    }
    if let Some(until) = filters.date_until_exclusive_ms {
        clauses.push(format!("m.created_at_ms < {until}"));
    }
    if let Some(tag) = &filters.tag {
        if tag.is_empty() || tag.len() > 128 || tag.contains('\'') || tag.contains('\0') {
            return Err(validation("invalid_tag_filter", "tag filter is invalid"));
        }
        let predicate = if matches!(filters.tag_selection, TagSelectionMode::Subtree) {
            "(tg.name = ?1 OR (tg.name >= (?1 || '/') AND tg.name < (?1 || '0')))"
        } else {
            "tg.name = ?1"
        };
        clauses.push(format!(
            "EXISTS (SELECT 1 FROM memo_tag mt JOIN tag tg ON tg.id = mt.tag_id WHERE mt.memo_id = m.memo_id AND {predicate})"
        ));
    }
    Ok(clauses)
}

fn push_boolean_clause(clauses: &mut Vec<String>, column: &str, value: Option<bool>) {
    if let Some(value) = value {
        clauses.push(format!("{column} = {}", u8::from(value)));
    }
}

fn order_sql(sort: &MemoSort, invert: bool) -> String {
    let primary_column = sort.primary_column();
    let secondary_column = sort.secondary_column();
    let pinned = sort.pinned_column();
    let direction = match (sort.direction, invert) {
        (SortDirection::Ascending, false) | (SortDirection::Descending, true) => "ASC",
        (SortDirection::Descending, false) | (SortDirection::Ascending, true) => "DESC",
    };
    let pin_direction = if invert { "ASC" } else { "DESC" };
    format!(
        "({pinned}) {pin_direction}, {primary_column} {direction}, {secondary_column} {direction}, m.memo_id {direction}"
    )
}

fn cursor_predicate(sort: &MemoSort, first_cursor_idx: usize, bound: CursorBound) -> String {
    let pin_idx = first_cursor_idx;
    let primary_idx = pin_idx + 1;
    let created_idx = primary_idx + 1;
    let memo_id_idx = created_idx + 1;
    let pin_cmp = match bound {
        CursorBound::ExclusiveBefore => ">",
        CursorBound::ExclusiveAfter | CursorBound::InclusiveAfter => "<",
    };
    let (temporal_cmp, id_cmp) = match (sort.direction, bound) {
        (SortDirection::Ascending, CursorBound::ExclusiveAfter)
        | (SortDirection::Descending, CursorBound::ExclusiveBefore) => (">", ">"),
        (SortDirection::Descending, CursorBound::ExclusiveAfter)
        | (SortDirection::Ascending, CursorBound::ExclusiveBefore) => ("<", "<"),
        (SortDirection::Ascending, CursorBound::InclusiveAfter) => (">", ">="),
        (SortDirection::Descending, CursorBound::InclusiveAfter) => ("<", "<="),
    };
    let primary_column = sort.primary_column();
    let secondary_column = sort.secondary_column();
    let pinned = sort.pinned_column();
    // Descending feed order is one index tuple. Expanding it into nested ORs
    // makes SQLite visit the entire active partition even for a rank-zero memo.
    if !sort.is_review() && sort.direction == SortDirection::Descending {
        let comparison = match bound {
            CursorBound::ExclusiveBefore => ">",
            CursorBound::ExclusiveAfter => "<",
            CursorBound::InclusiveAfter => "<=",
        };
        if sort.field == MemoSortField::CreatedAt {
            return format!(
                "(m.is_pinned, m.created_at_ms, m.memo_id) {comparison} (?{pin_idx}, ?{primary_idx}, ?{memo_id_idx})"
            );
        }
        return format!(
            "(m.is_pinned, m.updated_at_ms, m.created_at_ms, m.memo_id) {comparison} (?{pin_idx}, ?{primary_idx}, ?{created_idx}, ?{memo_id_idx})"
        );
    }
    format!(
        "({pinned} {pin_cmp} ?{pin_idx} OR ({pinned} = ?{pin_idx} AND \
         ({primary_column} {temporal_cmp} ?{primary_idx} OR \
          ({primary_column} = ?{primary_idx} AND \
           ({secondary_column} {temporal_cmp} ?{created_idx} OR \
            ({secondary_column} = ?{created_idx} AND m.memo_id {id_cmp} ?{memo_id_idx}))))))"
    )
}

/// Inclusive lexicographic predicate for a captured ordering boundary. Pin state is always the
/// leading descending key; temporal keys follow the selected sort direction.
fn boundary_predicate(sort: &MemoSort, first_idx: usize) -> String {
    let primary_idx = first_idx + 1;
    let created_idx = first_idx + 2;
    let memo_id_idx = first_idx + 3;
    let comparison = match sort.direction {
        SortDirection::Ascending => ">",
        SortDirection::Descending => "<",
    };
    let inclusive = match sort.direction {
        SortDirection::Ascending => ">=",
        SortDirection::Descending => "<=",
    };
    let primary_column = sort.primary_column();
    let secondary_column = sort.secondary_column();
    let pinned = sort.pinned_column();
    format!(
        "({pinned} < ?{first_idx} OR ({pinned} = ?{first_idx} AND \
         ({primary_column} {comparison} ?{primary_idx} OR \
          ({primary_column} = ?{primary_idx} AND \
           ({secondary_column} {comparison} ?{created_idx} OR \
            ({secondary_column} = ?{created_idx} AND m.memo_id {inclusive} ?{memo_id_idx}))))))"
    )
}

/// Full memo snapshot for `get_memo` (list summary + Markdown body from the workspace file).
#[derive(Debug, Clone, PartialEq)]
pub struct MemoSnapshot {
    pub summary: MemoSummary,
    /// Markdown body read from `workspace_root` / `source_path`.
    pub body: String,
}

/// Loads one memo projection by id and reads its Markdown body from `workspace_root`.
///
/// # Errors
///
/// Storage errors from `SQLite` or body I/O. Returns `Ok(None)` when the memo is absent.
/// A present projection with an unreadable body fails closed (never a silent empty body).
pub fn get_memo(
    connection: &Connection,
    workspace_root: &Path,
    memo_id: &str,
) -> Result<Option<MemoSnapshot>, lomo_core::LomoError> {
    let Some(summary) = get_memo_projection(connection, memo_id)? else {
        return Ok(None);
    };
    let body_path = workspace_root.join(&summary.source_path);
    let body = if summary.is_trashed
        && trash_record_relative_path(&summary.memo_id, &summary.source_path)
            .is_ok_and(|relative| workspace_root.join(relative.as_str()).is_file())
    {
        // The checksummed workspace trash record is the durable authority.  Never prefer a stale
        // or externally edited `trash/{id}.md` optimization while the record is present.
        read_trash_record_body(workspace_root, &summary)?
    } else {
        match std::fs::read_to_string(&body_path) {
            Ok(body) => body,
            Err(error) if summary.is_trashed && error.kind() == std::io::ErrorKind::NotFound => {
                // Legacy Direct workspaces may still have only the physical trash optimization;
                // use it until the next successful delete emits the canonical record.
                let trash_path = workspace_root
                    .join(lomo_workspace::LEGACY_TRASH_ROOT_NAME)
                    .join(format!("{}.md", summary.memo_id));
                std::fs::read_to_string(&trash_path).map_err(|trash_error| {
                    storage(
                        "memo_body_read_failed",
                        &format!(
                            "cannot read trashed memo body {}: {trash_error}",
                            trash_path.display()
                        ),
                    )
                })?
            }
            Err(error) => {
                return Err(storage(
                    "memo_body_read_failed",
                    &format!("cannot read memo body {}: {error}", body_path.display()),
                ));
            }
        }
    };
    Ok(Some(MemoSnapshot { summary, body }))
}

fn read_trash_record_body(
    workspace_root: &Path,
    summary: &MemoSummary,
) -> Result<String, lomo_core::LomoError> {
    let relative = trash_record_relative_path(&summary.memo_id, &summary.source_path)?;
    let path = workspace_root.join(relative.as_str());
    let bytes = std::fs::read(&path).map_err(|error| {
        storage(
            "memo_body_read_failed",
            &format!(
                "cannot read durable trash record {}: {error}",
                path.display()
            ),
        )
    })?;
    let record = decode_trash_record(&bytes)?;
    let identity_matches = record.memo_id == summary.memo_id;
    let projection_fingerprint_matches = record.source_fingerprint == summary.file_fingerprint;
    let body_fingerprint_matches = fingerprint_content(&record.body) == record.source_fingerprint;
    if !identity_matches || !projection_fingerprint_matches || !body_fingerprint_matches {
        return Err(corruption(
            "trash_record_projection_mismatch",
            "durable trash record does not match the projected memo snapshot",
        ));
    }
    Ok(record.body)
}

/// Loads one memo projection by id without touching workspace user bytes.
///
/// # Errors
///
/// Returns `SQLite` failures. `Ok(None)` means the projection has no such memo.
pub fn get_memo_projection(
    connection: &Connection,
    memo_id: &str,
) -> Result<Option<MemoSummary>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare(
            "SELECT m.memo_id, m.source_path, m.file_fingerprint, m.updated_at_ms, m.created_at_ms, \
                    m.has_todo, m.has_url, m.has_attachment, \
                    m.is_pinned, m.is_trashed, \
                    m.body_preview, m.content_revision, NULL AS rank, m.reminders_json, \
                    m.pending_operation_id IS NOT NULL, m.char_count, m.time_part, m.image_urls_json \
             FROM memo m \
             WHERE m.memo_id = ?1",
        )
        .map_err(|err| from_sqlite(&err))?;
    let mut rows = statement
        .query(params![memo_id])
        .map_err(|err| from_sqlite(&err))?;
    let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? else {
        return Ok(None);
    };
    let mut summaries = [memo_summary_from_row(row)?];
    attach_page_metadata(connection, &mut summaries)?;
    let summary = summaries
        .into_iter()
        .next()
        .ok_or_else(|| validation("memo_projection_missing", "summary vanished after attach"))?;
    Ok(Some(summary))
}

/// Loads one complete memo snapshot entirely from the app-private projection.
///
/// This is the SAF read path: user bytes cannot be reached through a filesystem path, so the
/// verified scan must have published the body in the same `SQLite` row as its summary. A migrated v3
/// row has `NULL` here and is rejected until a verified rebuild replaces it.
///
/// # Errors
///
/// Returns `SQLite` failures or `projection_rebuild_required` for a legacy/incomplete projection.
pub fn get_projected_memo(
    connection: &Connection,
    memo_id: &str,
) -> Result<Option<MemoSnapshot>, lomo_core::LomoError> {
    Ok(get_projected_memos(connection, &[memo_id.to_owned()])?
        .into_iter()
        .next())
}

/// One SQLite variable-binding page for `IN (...)` memo-id sets.
const MAX_BOUND_MEMO_IDS: usize = 256;

pub fn visit_projected_bodies(
    connection: &Connection,
    memo_ids: &[&str],
    mut visit: impl FnMut(&str, &str) -> Result<(), lomo_core::LomoError>,
) -> Result<(), lomo_core::LomoError> {
    if !(1..=MAX_BOUND_MEMO_IDS).contains(&memo_ids.len()) {
        return Err(validation(
            "invalid_projected_body_batch",
            "body reads require one nonempty binding page",
        ));
    }
    let placeholders = std::iter::repeat_n("?", memo_ids.len())
        .collect::<Vec<_>>()
        .join(",");
    let mut statement = connection
        .prepare(&format!(
            "SELECT memo_id, lomo_read_body(body) FROM memo WHERE memo_id IN ({placeholders})"
        ))
        .map_err(|error| from_sqlite(&error))?;
    let mut rows = statement
        .query(params_from_iter(memo_ids))
        .map_err(|error| from_sqlite(&error))?;
    let mut found = 0;
    while let Some(row) = rows.next().map_err(|error| from_sqlite(&error))? {
        let id = row
            .get_ref(0)
            .map_err(|error| from_sqlite(&error))?
            .as_str()
            .map_err(|error| corruption("invalid_projection_memo_id", &error.to_string()))?;
        let body = row.get_ref(1).map_err(|error| from_sqlite(&error))?.as_str_or_null()
            .map_err(|error| corruption("invalid_projection_memo_body", &error.to_string()))?
            .ok_or_else(|| {
                validation(
                    "projection_rebuild_required",
                    "memo body is absent from the durable projection; a verified rebuild is required",
                )
            })?;
        visit(id, body)?;
        found += 1;
    }
    if found != memo_ids.len() {
        return Err(validation("memo_not_found", "search candidate disappeared"));
    }
    Ok(())
}

/// Loads complete memo snapshots for a candidate set in bounded batched statements.
///
/// Same projection contract as [`get_projected_memo`], but one statement pair per
/// `MAX_BOUND_MEMO_IDS` ids instead of per memo, so a search page or fuzzy candidate set
/// hydrates inside a constant number of reads. Unknown ids simply yield no row.
///
/// # Errors
///
/// Returns `SQLite` failures or `projection_rebuild_required` for a legacy/incomplete projection.
pub fn get_projected_memos(
    connection: &Connection,
    memo_ids: &[String],
) -> Result<Vec<MemoSnapshot>, lomo_core::LomoError> {
    if memo_ids.is_empty() {
        return Ok(Vec::new());
    }
    let mut snapshots = Vec::with_capacity(memo_ids.len());
    for chunk in memo_ids.chunks(MAX_BOUND_MEMO_IDS) {
        let placeholders = std::iter::repeat_n("?", chunk.len())
            .collect::<Vec<_>>()
            .join(",");
        let bindings = chunk
            .iter()
            .map(|id| Value::Text(id.clone()))
            .collect::<Vec<_>>();
        let mut statement = connection
            .prepare(&format!(
                "SELECT m.memo_id, m.source_path, m.file_fingerprint, m.updated_at_ms, \
                 m.created_at_ms, m.has_todo, m.has_url, m.has_attachment, \
                 m.is_pinned, m.is_trashed, \
                 m.body_preview, m.content_revision, NULL AS rank, m.reminders_json, \
                 m.pending_operation_id IS NOT NULL, m.char_count, m.time_part, \
                 m.image_urls_json, lomo_read_body(m.body) \
                 FROM memo m WHERE m.memo_id IN ({placeholders})"
            ))
            .map_err(|err| from_sqlite(&err))?;
        let mut summaries = Vec::new();
        let mut bodies = Vec::new();
        {
            let mut rows = statement
                .query(params_from_iter(bindings.iter()))
                .map_err(|err| from_sqlite(&err))?;
            while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
                summaries.push(memo_summary_from_row(row)?);
                bodies.push(
                    row.get::<_, Option<String>>(18)
                        .map_err(|err| from_sqlite(&err))?,
                );
            }
        }
        attach_page_metadata(connection, &mut summaries)?;
        for (summary, body) in summaries.into_iter().zip(bodies) {
            let body = body.ok_or_else(|| {
                validation(
                    "projection_rebuild_required",
                    "memo body is absent from the durable projection; a verified rebuild is required",
                )
            })?;
            snapshots.push(MemoSnapshot { summary, body });
        }
    }
    Ok(snapshots)
}

/// Minimal preview-render source row for batched preview rendering (no full body, no tags/images).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MemoPreviewSource {
    pub memo_id: String,
    pub content_revision: u64,
    pub body_preview: String,
}

/// Reads `(memo_id, content_revision, body_preview)` for the requested memo ids in bounded statements.
///
/// # Errors
///
/// Returns `SQLite` storage failures or `invalid_content_revision` corruption if a stored revision
/// is negative.
pub fn get_memo_preview_sources(
    connection: &Connection,
    memo_ids: &[String],
) -> Result<BTreeMap<String, MemoPreviewSource>, lomo_core::LomoError> {
    let unique_ids: Vec<String> = memo_ids
        .iter()
        .filter(|id| !id.trim().is_empty())
        .cloned()
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();
    if unique_ids.is_empty() {
        return Ok(BTreeMap::new());
    }
    let mut sources = BTreeMap::new();
    for chunk in unique_ids.chunks(MAX_BOUND_MEMO_IDS) {
        let placeholders = std::iter::repeat_n("?", chunk.len())
            .collect::<Vec<_>>()
            .join(",");
        let bindings = chunk
            .iter()
            .map(|id| Value::Text(id.clone()))
            .collect::<Vec<_>>();
        let mut statement = connection
            .prepare(&format!(
                "SELECT memo_id, content_revision, body_preview \
                 FROM memo WHERE memo_id IN ({placeholders})"
            ))
            .map_err(|err| from_sqlite(&err))?;
        let mut rows = statement
            .query(params_from_iter(bindings.iter()))
            .map_err(|err| from_sqlite(&err))?;
        while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
            let memo_id: String = row.get(0).map_err(|err| from_sqlite(&err))?;
            let raw_revision: i64 = row.get(1).map_err(|err| from_sqlite(&err))?;
            let content_revision = u64::try_from(raw_revision).map_err(|_overflow| {
                corruption(
                    "invalid_content_revision",
                    "content_revision must be non-negative",
                )
            })?;
            let body_preview: String = row.get(2).map_err(|err| from_sqlite(&err))?;
            sources.insert(
                memo_id.clone(),
                MemoPreviewSource {
                    memo_id,
                    content_revision,
                    body_preview,
                },
            );
        }
    }
    Ok(sources)
}

/// Minimal materialized gallery row (identity, timestamps, ordered image paths; no body/tags/reminders).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GalleryRow {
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
    pub primary_image_geometry: Option<GalleryImageGeometry>,
}

/// Geometry and placeholder attached to one indexed image location.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GalleryImageGeometry {
    pub source_key: String,
    pub width: u32,
    pub height: u32,
    pub placeholder_argb: Option<u32>,
    pub thumbhash: Vec<u8>,
}

/// Bounded lightweight gallery page backed by `idx_memo_gallery`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GalleryPage {
    pub items: Vec<GalleryRow>,
    pub next_cursor: Option<PageCursor>,
    pub prev_cursor: Option<PageCursor>,
    pub high_water_revision: u64,
    pub query_fingerprint: String,
}

const GALLERY_FILTER_PREDICATE: &str =
    "m.is_trashed = 0 AND m.has_attachment = 1 AND m.image_urls_json <> '[]'";
const GALLERY_BAND_ITEMS: usize = 8;

fn gallery_cursor_for(
    row: &GalleryRow,
    query_fingerprint: String,
    high_water_revision: u64,
) -> PageCursor {
    PageCursor::new(
        query_fingerprint,
        None,
        row.is_pinned,
        row.created_at_ms,
        row.created_at_ms,
        row.memo_id.clone(),
        high_water_revision,
    )
}

fn gallery_row_from_sql(row: &Row<'_>) -> Result<GalleryRow, lomo_core::LomoError> {
    let raw_revision: i64 = row.get(6).map_err(|err| from_sqlite(&err))?;
    let content_revision = u64::try_from(raw_revision).map_err(|_overflow| {
        corruption(
            "invalid_content_revision",
            "content_revision must be non-negative",
        )
    })?;
    let image_urls_json: String = row.get(8).map_err(|err| from_sqlite(&err))?;
    let image_urls: Vec<String> = serde_json::from_str(&image_urls_json).map_err(|error| {
        corruption(
            "invalid_image_urls_projection",
            &format!("corrupt gallery image_urls_json: {error}"),
        )
    })?;
    Ok(GalleryRow {
        memo_id: row.get(0).map_err(|err| from_sqlite(&err))?,
        source_path: row.get(1).map_err(|err| from_sqlite(&err))?,
        time_part: row.get(2).map_err(|err| from_sqlite(&err))?,
        created_at_ms: row.get(3).map_err(|err| from_sqlite(&err))?,
        updated_at_ms: row.get(4).map_err(|err| from_sqlite(&err))?,
        is_pinned: row.get::<_, i64>(5).map_err(|err| from_sqlite(&err))? != 0,
        content_revision,
        file_fingerprint: row.get(7).map_err(|err| from_sqlite(&err))?,
        image_urls,
        layout_band_id: None,
        primary_image_geometry: None,
    })
}

fn gallery_side_exists(
    connection: &Connection,
    cmp: &str,
    row: &GalleryRow,
) -> Result<bool, lomo_core::LomoError> {
    let sql = format!(
        "SELECT EXISTS(SELECT 1 FROM memo m INDEXED BY idx_memo_gallery \
         WHERE {GALLERY_FILTER_PREDICATE} \
         AND (m.is_pinned, m.created_at_ms, m.memo_id) {cmp} (?1, ?2, ?3))"
    );
    let exists: i64 = connection
        .query_row(
            &sql,
            params![i64::from(row.is_pinned), row.created_at_ms, row.memo_id],
            |r| r.get(0),
        )
        .map_err(|err| from_sqlite(&err))?;
    Ok(exists != 0)
}

fn scan_gallery_rows(
    connection: &Connection,
    bound: Option<(i64, i64, String)>,
    cmp: &str,
    invert: bool,
    fetch_limit: i64,
    capacity: usize,
) -> Result<Vec<GalleryRow>, lomo_core::LomoError> {
    let order_sql = if invert {
        "ORDER BY m.is_pinned ASC, m.created_at_ms ASC, m.memo_id ASC"
    } else {
        "ORDER BY m.is_pinned DESC, m.created_at_ms DESC, m.memo_id DESC"
    };
    let bound_sql = if bound.is_some() {
        format!("AND (m.is_pinned, m.created_at_ms, m.memo_id) {cmp} (?2, ?3, ?4)")
    } else {
        String::new()
    };
    let sql = format!(
        "SELECT m.memo_id, m.source_path, m.time_part, m.created_at_ms, m.updated_at_ms, \
         m.is_pinned, m.content_revision, m.file_fingerprint, m.image_urls_json \
         FROM memo m INDEXED BY idx_memo_gallery WHERE {GALLERY_FILTER_PREDICATE} \
         {bound_sql} {order_sql} LIMIT ?1"
    );
    let mut statement = connection.prepare(&sql).map_err(|err| from_sqlite(&err))?;
    let mut rows = match bound {
        Some((pin, created_at_ms, memo_id)) => {
            statement.query(params![fetch_limit, pin, created_at_ms, memo_id])
        }
        None => statement.query(params![fetch_limit]),
    }
    .map_err(|err| from_sqlite(&err))?;
    let mut items = Vec::with_capacity(capacity);
    while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
        items.push(gallery_row_from_sql(row)?);
    }
    Ok(items)
}

/// Queries one lightweight gallery cursor page using `idx_memo_gallery` (`LIMIT page_size + 1`,
/// opposite-side `EXISTS`, zero `COUNT(*)` and zero body/tags/reminders transfers).
///
/// # Errors
///
/// Returns `stale_cursor` / `invalid_page_cursor` for invalid cursors, `corruption` if
/// `image_urls_json` or `content_revision` is corrupt, and `SQLite` storage failures.
pub fn query_gallery_page(
    connection: &Connection,
    start: MemoQueryStart<'_>,
    page_size: PageSize,
    high_water_revision: u64,
) -> Result<GalleryPage, lomo_core::LomoError> {
    query_gallery_page_with_layout(connection, start, page_size, high_water_revision, None)
}

pub fn query_gallery_page_with_layout(
    connection: &Connection,
    start: MemoQueryStart<'_>,
    page_size: PageSize,
    high_water_revision: u64,
    zone: Option<&jiff::tz::TimeZone>,
) -> Result<GalleryPage, lomo_core::LomoError> {
    let order = zone.map_or_else(
        || "gallery:v1".to_owned(),
        |zone| format!("gallery:month-bands:v2:{GALLERY_BAND_ITEMS}:{zone:?}"),
    );
    let query_fingerprint = fingerprint_query(None, &order, TOKENIZER_VERSION);
    let limit_usize = usize::try_from(page_size.get()).map_err(|_overflow| {
        validation("invalid_page_size", "gallery page size exceeds usize range")
    })?;
    let lookahead = if zone.is_some() {
        GALLERY_BAND_ITEMS
    } else {
        1
    };
    let capacity = limit_usize + lookahead;
    let fetch_limit =
        i64::try_from(capacity).map_err(|err| validation("invalid_page_size", &err.to_string()))?;

    let (bound_tuple, cmp, invert, is_head_start): (Option<(i64, i64, String)>, &str, bool, bool) =
        match start {
            MemoQueryStart::Head => (None, "<", false, true),
            MemoQueryStart::After(cursor) | MemoQueryStart::Before(cursor) => {
                cursor.validate_against(&query_fingerprint, high_water_revision)?;
                cursor.validated_sort_rank(false)?;
                let invert = matches!(start, MemoQueryStart::Before(_));
                (
                    Some((
                        i64::from(cursor.sort_pinned),
                        cursor.sort_primary_ms,
                        cursor.sort_memo_id.clone(),
                    )),
                    if invert { ">" } else { "<" },
                    invert,
                    false,
                )
            }
            MemoQueryStart::AtMemo(memo_id) => {
                let anchor = gallery_anchor(connection, memo_id, zone)?;
                anchor.map_or((None, "<", false, true), |tuple| {
                    (Some(tuple), "<=", false, false)
                })
            }
        };

    let mut items = scan_gallery_rows(connection, bound_tuple, cmp, invert, fetch_limit, capacity)?;
    let take = if let Some(zone) = zone {
        assign_gallery_bands(connection, &mut items, invert, zone)?;
        items.get(limit_usize - 1).map_or(items.len(), |edge| {
            items
                .iter()
                .skip(limit_usize)
                .take_while(|item| item.layout_band_id == edge.layout_band_id)
                .count()
                + limit_usize
        })
    } else {
        limit_usize
    };
    let has_more_in_scan_dir = items.len() > take;
    if has_more_in_scan_dir {
        items.truncate(take);
    }
    if invert {
        items.reverse();
    }
    if zone.is_some() {
        attach_gallery_image_geometry(connection, &mut items)?;
    }

    let (has_before, has_after) = match (items.first(), items.last()) {
        (Some(first), Some(last)) => {
            if invert {
                let after = gallery_side_exists(connection, "<", last)?;
                (has_more_in_scan_dir, after)
            } else {
                let before = if is_head_start {
                    false
                } else {
                    gallery_side_exists(connection, ">", first)?
                };
                (before, has_more_in_scan_dir)
            }
        }
        _ => (false, false),
    };

    let prev_cursor = items
        .first()
        .filter(|_| has_before)
        .map(|first| gallery_cursor_for(first, query_fingerprint.clone(), high_water_revision));
    let next_cursor = items
        .last()
        .filter(|_| has_after)
        .map(|last| gallery_cursor_for(last, query_fingerprint.clone(), high_water_revision));

    Ok(GalleryPage {
        items,
        next_cursor,
        prev_cursor,
        high_water_revision,
        query_fingerprint,
    })
}

fn gallery_anchor(
    connection: &Connection,
    memo_id: &str,
    zone: Option<&jiff::tz::TimeZone>,
) -> Result<Option<(i64, i64, String)>, lomo_core::LomoError> {
    let anchor = connection
        .query_row(
            &format!(
                "SELECT m.is_pinned, m.created_at_ms, m.memo_id FROM memo m
                 WHERE m.memo_id = ?1 AND {GALLERY_FILTER_PREDICATE}"
            ),
            params![memo_id],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .optional()
        .map_err(|err| from_sqlite(&err))?;
    match (anchor, zone) {
        (Some(anchor), Some(zone)) => gallery_band_start(connection, anchor, zone).map(Some),
        (anchor, _) => Ok(anchor),
    }
}

fn attach_gallery_image_geometry(
    connection: &Connection,
    items: &mut [GalleryRow],
) -> Result<(), lomo_core::LomoError> {
    let paths = items
        .iter()
        .filter_map(|item| item.image_urls.first())
        .collect::<BTreeSet<_>>();
    if paths.is_empty() {
        return Ok(());
    }
    let keys = serde_json::to_string(&paths)
        .map_err(|error| corruption("gallery_image_paths", &error.to_string()))?;
    let mut query = connection
        .prepare(
            "SELECT refs.value, facts.source_key, facts.width, facts.height, facts.thumbhash
         FROM json_each(?1) AS refs
         JOIN media_index AS facts ON facts.source_key = CASE
           WHEN instr(refs.value, '/') = 0 THEN (
             SELECT min(location) FROM (
               SELECT location FROM media_location INDEXED BY idx_media_location_basename
               WHERE scan = (SELECT active_scan FROM media_location_scan WHERE id = 1)
                 AND basename = refs.value
               LIMIT 2
             ) HAVING count(*) = 1
           )
           ELSE coalesce((
             SELECT location FROM media_location
             WHERE scan = (SELECT active_scan FROM media_location_scan WHERE id = 1)
               AND relative_path = refs.value
           ), refs.value)
         END",
        )
        .map_err(|error| from_sqlite(&error))?;
    let geometry = query
        .query_map([keys], |row| {
            let hash: Vec<u8> = row.get(4)?;
            let placeholder_argb = lomo_media::thumbhash_placeholder_argb(&hash);
            Ok((
                row.get::<_, String>(0)?,
                GalleryImageGeometry {
                    source_key: row.get(1)?,
                    width: row.get(2)?,
                    height: row.get(3)?,
                    placeholder_argb,
                    thumbhash: hash,
                },
            ))
        })
        .map_err(|error| from_sqlite(&error))?
        .collect::<Result<BTreeMap<_, _>, _>>()
        .map_err(|error| from_sqlite(&error))?;
    for item in items {
        if let Some(path) = item.image_urls.first() {
            item.primary_image_geometry = geometry
                .get(path)
                .cloned()
                .filter(|facts| facts.width > 0 && facts.height > 0);
        }
    }
    Ok(())
}

fn gallery_band_start(
    connection: &Connection,
    anchor: (i64, i64, String),
    zone: &jiff::tz::TimeZone,
) -> Result<(i64, i64, String), lomo_core::LomoError> {
    let month = gallery_month_bounds(anchor.1, zone)?;
    let offset = gallery_month_ordinal(connection, anchor.0, anchor.1, &anchor.2, month)?
        % GALLERY_BAND_ITEMS;
    if offset == 0 {
        return Ok(anchor);
    }
    let limit =
        i64::try_from(offset).map_err(|err| validation("invalid_page_size", &err.to_string()))?;
    let first = scan_gallery_rows(connection, Some(anchor), ">", true, limit, offset)?
        .pop()
        .ok_or_else(|| corruption("gallery_layout_anchor", "a month band has no leading memo"))?;
    Ok((
        i64::from(first.is_pinned),
        first.created_at_ms,
        first.memo_id,
    ))
}

fn assign_gallery_bands(
    connection: &Connection,
    items: &mut [GalleryRow],
    invert: bool,
    zone: &jiff::tz::TimeZone,
) -> Result<(), lomo_core::LomoError> {
    let mut previous = None;
    let mut ordinal = 0;
    for item in items {
        let month = gallery_month_bounds(item.created_at_ms, zone)?;
        let group = (i64::from(item.is_pinned), month.start);
        ordinal = if previous != Some(group) {
            gallery_month_ordinal(
                connection,
                group.0,
                item.created_at_ms,
                &item.memo_id,
                month,
            )?
        } else if invert {
            ordinal.checked_sub(1).ok_or_else(|| {
                corruption(
                    "gallery_layout_ordinal",
                    "a reversed month band preceded its first item",
                )
            })?
        } else {
            ordinal + 1
        };
        item.layout_band_id = Some(format!(
            "{}:{}:{}",
            group.0,
            group.1,
            ordinal / GALLERY_BAND_ITEMS
        ));
        previous = Some(group);
    }
    Ok(())
}

fn gallery_month_bounds(
    time: i64,
    zone: &jiff::tz::TimeZone,
) -> Result<std::ops::Range<i64>, lomo_core::LomoError> {
    let invalid_date = |err: jiff::Error| validation("invalid_gallery_date", &err.to_string());
    let instant = jiff::Timestamp::from_millisecond(time).map_err(invalid_date)?;
    let local = zone.to_datetime(instant).date().first_of_month();
    let at_midnight = |date: jiff::civil::Date| {
        date.to_zoned_datetime(zone.clone())
            .map(|month| month.timestamp().as_millisecond())
            .map_err(invalid_date)
    };
    let monthly_bounds = |first: jiff::civil::Date| {
        let start = at_midnight(first)?;
        let end = if first.year() == jiff::civil::Date::MAX.year() && first.month() == 12 {
            i64::MAX
        } else {
            at_midnight(
                first
                    .checked_add(jiff::Span::new().months(1))
                    .map_err(invalid_date)?,
            )?
        };
        Ok::<_, lomo_core::LomoError>(start..end)
    };
    let bounds = monthly_bounds(local)?;
    if time >= bounds.end {
        // The offset can move back across midnight at a month boundary. Keep bands
        // ordered by instant using the first occurrence of that boundary.
        monthly_bounds(
            local
                .checked_add(jiff::Span::new().months(1))
                .map_err(invalid_date)?,
        )
    } else {
        Ok(bounds)
    }
}

fn gallery_month_ordinal(
    connection: &Connection,
    pinned: i64,
    created_at: i64,
    memo_id: &str,
    month: std::ops::Range<i64>,
) -> Result<usize, lomo_core::LomoError> {
    let count = connection
        .query_row(
            &format!(
                "SELECT count(*) FROM memo m INDEXED BY idx_memo_gallery
             WHERE {GALLERY_FILTER_PREDICATE} AND m.is_pinned = ?1
               AND m.created_at_ms >= ?2
               AND (m.created_at_ms, m.memo_id) > (?3, ?4)
               AND m.created_at_ms < ?5"
            ),
            params![pinned, month.start, created_at, memo_id, month.end],
            |row| row.get::<_, i64>(0),
        )
        .map_err(|err| from_sqlite(&err))?;
    usize::try_from(count).map_err(|err| corruption("gallery_layout_ordinal", &err.to_string()))
}

/// Reads the one canonical fingerprint shared by every memo projected from a source document.
///
/// # Errors
///
/// Returns corruption when sibling rows disagree, because no caller may guess which document
/// revision is authoritative.
pub fn source_document_fingerprint(
    connection: &Connection,
    source_path: &str,
) -> Result<Option<String>, lomo_core::LomoError> {
    distinct_source_fingerprints(connection, source_path, None)
}

/// Reads the canonical fingerprint every OTHER memo row of one source document attests.
///
/// The row identified by `memo_id` never attests for itself: a trashed memo whose durable
/// record is being re-merged must not keep its own drifted fingerprint as "the document
/// fingerprint" once no sibling row can back it.
///
/// # Errors
///
/// Same contract as [`source_document_fingerprint`].
pub fn sibling_document_fingerprint(
    connection: &Connection,
    source_path: &str,
    memo_id: &str,
) -> Result<Option<String>, lomo_core::LomoError> {
    distinct_source_fingerprints(connection, source_path, Some(memo_id))
}

fn distinct_source_fingerprints(
    connection: &Connection,
    source_path: &str,
    exclude_memo_id: Option<&str>,
) -> Result<Option<String>, lomo_core::LomoError> {
    let _path = lomo_workspace::WorkspaceRelativePath::parse(source_path)?;
    let mut statement = connection
        .prepare(if exclude_memo_id.is_some() {
            "SELECT DISTINCT file_fingerprint FROM memo WHERE source_path = ?1 \
             AND memo_id <> ?2 AND pending_operation_id IS NULL \
             ORDER BY file_fingerprint LIMIT 2"
        } else {
            "SELECT DISTINCT file_fingerprint FROM memo WHERE source_path = ?1 \
             AND pending_operation_id IS NULL ORDER BY file_fingerprint LIMIT 2"
        })
        .map_err(|error| from_sqlite(&error))?;
    let fingerprints: Vec<String> = if let Some(memo_id) = exclude_memo_id {
        statement
            .query_map(params![source_path, memo_id], |row| row.get::<_, String>(0))
            .map_err(|error| from_sqlite(&error))?
            .collect::<Result<Vec<_>, _>>()
            .map_err(|error| from_sqlite(&error))?
    } else {
        statement
            .query_map(params![source_path], |row| row.get::<_, String>(0))
            .map_err(|error| from_sqlite(&error))?
            .collect::<Result<Vec<_>, _>>()
            .map_err(|error| from_sqlite(&error))?
    };
    match fingerprints.as_slice() {
        [] => Ok(None),
        [fingerprint] => Ok(Some(fingerprint.clone())),
        _ => Err(corruption(
            "inconsistent_source_document_fingerprint",
            "memos from one source document disagree on its fingerprint",
        )),
    }
}

/// Active memo ids projected from one source document path (excludes trash and in-flight ops).
///
/// # Errors
///
/// Path validation or `SQLite` projection failures.
pub fn active_memo_ids_for_source_path(
    connection: &Connection,
    source_path: &str,
) -> Result<Vec<String>, lomo_core::LomoError> {
    let _path = lomo_workspace::WorkspaceRelativePath::parse(source_path)?;
    let mut statement = connection
        .prepare(
            "SELECT memo_id FROM memo WHERE source_path = ?1 AND is_trashed = 0 \
             AND pending_operation_id IS NULL ORDER BY memo_id",
        )
        .map_err(|error| from_sqlite(&error))?;
    let ids = statement
        .query_map(params![source_path], |row| row.get::<_, String>(0))
        .map_err(|error| from_sqlite(&error))?
        .collect::<Result<Vec<_>, _>>()
        .map_err(|error| from_sqlite(&error))?;
    Ok(ids)
}

/// Every memo id projected from one source document path in any lifecycle state — active or
/// trashed — excluding in-flight pending rows.
///
/// A deleted source document retires all of them: trashed rows are re-derived from their
/// durable trash records, which carry the only fingerprint authority left once the document
/// is gone.
///
/// # Errors
///
/// Path validation or `SQLite` projection failures.
pub fn memo_ids_for_source_path(
    connection: &Connection,
    source_path: &str,
) -> Result<Vec<String>, lomo_core::LomoError> {
    let _path = lomo_workspace::WorkspaceRelativePath::parse(source_path)?;
    let mut statement = connection
        .prepare(
            "SELECT memo_id FROM memo WHERE source_path = ?1 \
             AND pending_operation_id IS NULL ORDER BY memo_id",
        )
        .map_err(|error| from_sqlite(&error))?;
    let ids = statement
        .query_map(params![source_path], |row| row.get::<_, String>(0))
        .map_err(|error| from_sqlite(&error))?
        .collect::<Result<Vec<_>, _>>()
        .map_err(|error| from_sqlite(&error))?;
    Ok(ids)
}

/// Hydrates tags and incoming-link counts inside the page snapshot. Keep the number of
/// statements independent of the number of visible cards.
fn attach_page_metadata(
    connection: &Connection,
    items: &mut [MemoSummary],
) -> Result<(), lomo_core::LomoError> {
    if items.is_empty() {
        return Ok(());
    }
    let ids = items
        .iter()
        .map(|item| item.memo_id.as_str())
        .collect::<Vec<_>>();
    let page = serde_json::to_string(&ids)
        .map_err(|error| validation("invalid_page_ids", &error.to_string()))?;
    let mut metadata = ids
        .into_iter()
        .map(|id| (id.to_owned(), (Vec::<String>::new(), 0_u32)))
        .collect::<BTreeMap<_, _>>();
    let backlinks = crate::memo_reference::BACKLINKS;
    let mut stmt = connection
        .prepare_cached(&format!(
            "WITH page(id) AS (SELECT value FROM json_each(?1))
             SELECT mt.memo_id, tg.name, 0 FROM memo_tag mt
             JOIN tag tg ON tg.id = mt.tag_id
             WHERE mt.memo_id IN (SELECT id FROM page)
             UNION ALL
             SELECT t.memo_id, NULL, count(DISTINCT s.memo_id)
             {backlinks} AND t.memo_id IN (SELECT id FROM page)
             GROUP BY t.memo_id
             ORDER BY 1, 2"
        ))
        .map_err(|err| from_sqlite(&err))?;
    let mut rows = stmt.query([page]).map_err(|err| from_sqlite(&err))?;
    while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
        let id: String = row.get(0).map_err(|err| from_sqlite(&err))?;
        let (tags, count) = metadata.get_mut(id.as_str()).ok_or_else(|| {
            validation(
                "memo_metadata_owner_missing",
                "metadata owner outside the requested page",
            )
        })?;
        if let Some(tag) = row
            .get::<_, Option<String>>(1)
            .map_err(|err| from_sqlite(&err))?
        {
            tags.push(tag);
        } else {
            *count = row.get(2).map_err(|err| from_sqlite(&err))?;
        }
    }
    for item in items {
        (item.tags, item.backlink_count) = metadata
            .remove(&item.memo_id)
            .ok_or_else(|| validation("memo_metadata_owner_missing", "missing page metadata"))?;
    }
    Ok(())
}

/// Reads aggregate stats projection.
///
/// # Errors
///
/// Storage errors when the stats table is missing or unreadable.
pub fn query_stats(connection: &Connection) -> Result<StoreStats, lomo_core::LomoError> {
    let read = |key: &str| -> Result<i64, lomo_core::LomoError> {
        connection
            .query_row(
                "SELECT value_i64 FROM stats WHERE key = ?1",
                params![key],
                |row| row.get(0),
            )
            .optional()
            .map_err(|err| from_sqlite(&err))?
            .ok_or_else(|| validation("missing_stats_key", &format!("stats key missing: {key}")))
    };
    Ok(StoreStats {
        memo_count: read("memo_count")?,
        pinned_count: read("pinned_count")?,
        trashed_count: read("trashed_count")?,
        tag_count: read("tag_count")?,
    })
}

/// Reads the complete active sidebar projection without paging through memo bodies.
///
/// # Errors
///
/// Storage errors when the memo/tag projection is unreadable.
pub fn query_sidebar_projection(
    connection: &Connection,
) -> Result<SidebarProjection, lomo_core::LomoError> {
    let stats = query_stats(connection)?;
    let memo_count = stats.memo_count.saturating_sub(stats.trashed_count);

    let mut date_statement = connection
        .prepare(
            "WITH buckets AS MATERIALIZED (
                 SELECT hour_start_ms, memo_count,
                     date(hour_start_ms / 1000, 'unixepoch', 'localtime') AS first_date,
                     date((hour_start_ms + 3599999) / 1000, 'unixepoch', 'localtime') AS last_date
                 FROM daily_stats
             ), contributions AS (
                 SELECT first_date AS local_date, memo_count FROM buckets
                 WHERE first_date = last_date
                 UNION ALL
                 SELECT date(m.created_at_ms / 1000, 'unixepoch', 'localtime'), 1
                 FROM buckets b
                 CROSS JOIN memo m INDEXED BY idx_memo_stats_active_time
                 ON m.created_at_ms >= b.hour_start_ms AND m.created_at_ms < b.hour_start_ms + 3600000
                 WHERE b.first_date IS NOT b.last_date AND m.is_trashed = 0
             )
             SELECT local_date, SUM(memo_count) FROM contributions GROUP BY local_date ORDER BY local_date",

        )
        .map_err(|err| from_sqlite(&err))?;
    let date_rows = date_statement
        .query_map([], |row| {
            Ok(SidebarDateCount {
                date: row.get(0)?,
                count: row.get(1)?,
            })
        })
        .map_err(|err| from_sqlite(&err))?;
    let mut date_counts = Vec::new();
    for row in date_rows {
        date_counts.push(row.map_err(|err| from_sqlite(&err))?);
    }

    let tag_counts = query_active_tag_counts(connection)?;

    Ok(SidebarProjection {
        schema_version: SIDEBAR_PROJECTION_SCHEMA,
        memo_count,
        date_counts,
        tag_counts,
    })
}

pub fn query_active_tag_counts(
    connection: &Connection,
) -> Result<Vec<SidebarTagCount>, lomo_core::LomoError> {
    let mut tag_statement = connection
        .prepare(
            "SELECT tg.name, ts.active_count FROM tag_stats ts JOIN tag tg ON tg.id = ts.tag_id
             WHERE ts.active_count > 0 ORDER BY ts.active_count DESC, tg.name",
        )
        .map_err(|err| from_sqlite(&err))?;
    let tag_rows = tag_statement
        .query_map([], |row| {
            Ok(SidebarTagCount {
                name: row.get(0)?,
                count: row.get(1)?,
            })
        })
        .map_err(|err| from_sqlite(&err))?;
    let mut tag_counts = Vec::new();
    for row in tag_rows {
        tag_counts.push(row.map_err(|err| from_sqlite(&err))?);
    }

    Ok(tag_counts)
}

/// Counts the rows `query_memos` would return for this query without transferring any of them.
///
/// # Errors
///
/// Storage errors or invalid tag filters (same predicate set as `query_memos`).
pub fn query_count(
    connection: &Connection,
    query: &MemoQuery,
) -> Result<u64, lomo_core::LomoError> {
    reject_search_text(query)?;
    register_review_functions(connection, &query.sort)?;
    count_rows(connection, query, None, None)
}

/// Placement evidence for a bounded-window refresh merge.
///
/// Which of `memo_ids` still satisfy `query`, split by where they sort
/// relative to the reply window — [`MemoWindowSides::above`] ranks strictly
/// before `head`, [`MemoWindowSides::below`] ranks strictly after `tail`,
/// and both lists are in live query order.
///
/// The bounds are the reply's own minted cursors reused as pure ordering
/// bounds: no revision or fingerprint validation applies, because a bound is
/// position evidence from an adjacent snapshot, not a pagination
/// continuation. A `None` bound means the reply window already touches that
/// edge (rank 0 / the last row), so its side is empty by definition.
///
/// # Errors
///
/// Storage errors or invalid tag filters (same predicate set as `query_memos`).
pub fn memos_matching_window(
    connection: &Connection,
    query: &MemoQuery,
    memo_ids: &[String],
    head: Option<&PageCursor>,
    tail: Option<&PageCursor>,
) -> Result<MemoWindowSides, lomo_core::LomoError> {
    reject_search_text(query)?;
    if memo_ids.is_empty() || (head.is_none() && tail.is_none()) {
        return Ok(MemoWindowSides::default());
    }
    register_review_functions(connection, &query.sort)?;
    // The id list travels as one JSON parameter — a single statement keeps the
    // ORDER BY global across the whole set instead of one ordering per chunk.
    let ids_json = serde_json::to_string(memo_ids).map_err(|error| {
        validation(
            "invalid_memo_id_set",
            &format!("cannot encode the memo id set: {error}"),
        )
    })?;
    Ok(MemoWindowSides {
        above: matching_window_side(
            connection,
            query,
            &ids_json,
            head.map(|cursor| (cursor, CursorBound::ExclusiveBefore)),
        )?,
        below: matching_window_side(
            connection,
            query,
            &ids_json,
            tail.map(|cursor| (cursor, CursorBound::ExclusiveAfter)),
        )?,
    })
}

fn matching_window_side(
    connection: &Connection,
    query: &MemoQuery,
    ids_json: &str,
    bound: Option<(&PageCursor, CursorBound)>,
) -> Result<Vec<String>, lomo_core::LomoError> {
    let Some((cursor, cursor_bound)) = bound else {
        return Ok(Vec::new());
    };
    let _rank = cursor.validated_sort_rank(false)?;
    let PredicateSql {
        where_sql,
        first_cursor_index,
    } = predicate_sql(query, None, Some(cursor_bound))?;
    let ids_idx = first_cursor_index + 4;
    let sql = format!(
        "SELECT m.memo_id FROM memo m WHERE {where_sql} \
         AND m.memo_id IN (SELECT value FROM json_each(?{ids_idx})) \
         ORDER BY {}",
        order_sql(&query.sort, false),
    );
    let mut bindings = bind_query(query, None, Some(cursor), None);
    bindings.push(Value::Text(ids_json.to_owned()));
    let mut statement = connection.prepare(&sql).map_err(|err| from_sqlite(&err))?;
    let rows = statement
        .query_map(params_from_iter(bindings.iter()), |row| {
            row.get::<_, String>(0)
        })
        .map_err(|err| from_sqlite(&err))?;
    let mut ids = Vec::new();
    for row in rows {
        ids.push(row.map_err(|err| from_sqlite(&err))?);
    }
    Ok(ids)
}

/// One compact materialized statistics row (no body bytes cross the boundary).
///
/// Carries the memo identity and its deduplicated tag facts so statistics aggregation reads
/// exactly one joined scan instead of re-reading bodies or issuing per-memo tag queries.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MemoStatisticsRow {
    pub memo_id: String,
    pub created_at_ms: i64,
    pub word_count: i64,
    pub char_count: i64,
    pub tags: Vec<String>,
}

/// Reads the materialized statistics rows for every active memo in one joined scan.
///
/// The LEFT JOIN fans out one row per (memo, tag); consecutive same-memo rows fold into a single
/// [`MemoStatisticsRow`] whose `tags` arrive in canonical (sorted) order.
///
/// # Errors
///
/// Storage errors when the memo projection is unreadable.
pub fn query_memo_statistics_rows(
    connection: &Connection,
) -> Result<Vec<MemoStatisticsRow>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare(
            "SELECT m.memo_id, m.created_at_ms, m.word_count, m.char_count, tg.name \
             FROM memo m \
             LEFT JOIN memo_tag mt ON mt.memo_id = m.memo_id \
             LEFT JOIN tag tg ON tg.id = mt.tag_id \
             WHERE m.is_trashed = 0 \
             ORDER BY m.memo_id, tg.name",
        )
        .map_err(|err| from_sqlite(&err))?;
    let mut rows = statement
        .query(params![])
        .map_err(|err| from_sqlite(&err))?;
    let mut out: Vec<MemoStatisticsRow> = Vec::new();
    while let Some(row) = rows.next().map_err(|err| from_sqlite(&err))? {
        let memo_id = row.get::<_, String>(0).map_err(|err| from_sqlite(&err))?;
        let tag = row
            .get::<_, Option<String>>(4)
            .map_err(|err| from_sqlite(&err))?;
        match out.last_mut() {
            Some(last) if last.memo_id == memo_id => {
                if let Some(tag) = tag {
                    last.tags.push(tag);
                }
            }
            _ => out.push(MemoStatisticsRow {
                memo_id,
                created_at_ms: row.get(1).map_err(|err| from_sqlite(&err))?,
                word_count: row.get(2).map_err(|err| from_sqlite(&err))?,
                char_count: row.get(3).map_err(|err| from_sqlite(&err))?,
                tags: tag.into_iter().collect(),
            }),
        }
    }
    Ok(out)
}

/// One projected attachment reference with its owner's lifecycle bit.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProjectedAttachmentRef {
    /// Memo that owns the reference.
    pub memo_id: String,
    /// Canonical relative attachment path exactly as the memo body names it.
    pub relative_path: String,
    /// Whether the owning memo is currently trashed.
    pub is_trashed: bool,
}

/// Lists every projected attachment reference in one scan.
///
/// `attachment_ref` rows cover all attachment types (images and audio) and are refreshed with the
/// owning memo's projection, so trashed memos still contribute their last projected references.
///
/// # Errors
///
/// Storage errors when the projection cannot be read.
pub fn list_projected_attachment_refs(
    connection: &Connection,
) -> Result<Vec<ProjectedAttachmentRef>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare(
            "SELECT a.memo_id, a.relative_path, m.is_trashed \
             FROM attachment_ref a JOIN memo m ON m.memo_id = a.memo_id \
             ORDER BY a.memo_id, a.relative_path",
        )
        .map_err(|err| from_sqlite(&err))?;
    let rows = statement
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i64>(2)?,
            ))
        })
        .map_err(|err| from_sqlite(&err))?;
    let mut out = Vec::new();
    for row in rows {
        let (memo_id, relative_path, is_trashed) = row.map_err(|err| from_sqlite(&err))?;
        out.push(ProjectedAttachmentRef {
            memo_id,
            relative_path,
            is_trashed: is_trashed != 0,
        });
    }
    Ok(out)
}

/// One attachment in the browsing projection, with a bounded owner preview.
pub struct AttachmentBrowserRow {
    pub relative_path: lomo_core::RelativeWorkspacePath,
    pub owners: Vec<String>,
}

/// One path-ordered attachment window.
pub struct AttachmentBrowserPage {
    pub items: Vec<AttachmentBrowserRow>,
    pub previous: Option<lomo_core::RelativeWorkspacePath>,
    pub next: Option<lomo_core::RelativeWorkspacePath>,
}

pub fn query_attachment_page(
    connection: &Connection,
    edge: Option<(&lomo_core::RelativeWorkspacePath, bool)>,
    page_size: PageSize,
) -> Result<AttachmentBrowserPage, lomo_core::LomoError> {
    let backward = edge.is_some_and(|(_, backward)| backward);
    let (comparison, direction) = if backward {
        ("<", "DESC")
    } else {
        (">", "ASC")
    };
    let bound = edge.map_or("", |(path, _)| path.as_str());
    let retention = i64::try_from(crate::DEFAULT_HISTORY_MEDIA_RETENTION_REVISIONS)
        .map_err(|error| validation("invalid_history_retention", &error.to_string()))?;
    // The revision index can stop at the first revision outside the retention window.
    let retained = "NOT EXISTS(SELECT 1 FROM revision_index r
        WHERE r.memo_id = h.memo_id AND r.revision > h.revision
        ORDER BY r.revision DESC LIMIT 1 OFFSET ?3 - 1)";
    let sql = format!(
        "WITH current_paths AS (
            SELECT DISTINCT relative_path FROM attachment_ref
            WHERE relative_path {comparison} ?1 ORDER BY relative_path {direction} LIMIT ?2
         ), history_paths AS (
            SELECT DISTINCT relative_path FROM history_attachment_ref h
            WHERE relative_path {comparison} ?1 AND {retained}
            ORDER BY relative_path {direction} LIMIT ?2
         )
         SELECT relative_path FROM current_paths UNION SELECT relative_path FROM history_paths
         ORDER BY relative_path {direction} LIMIT ?2"
    );
    let limit = usize::try_from(page_size.get())
        .map_err(|error| validation("invalid_page_size", &error.to_string()))?;
    let mut statement = connection
        .prepare(&sql)
        .map_err(|error| from_sqlite(&error))?;
    let mut paths = statement
        .query_map(
            params![bound, i64::from(page_size.get()) + 1, retention],
            |row| row.get::<_, String>(0),
        )
        .map_err(|error| from_sqlite(&error))?
        .collect::<Result<Vec<_>, _>>()
        .map_err(|error| from_sqlite(&error))?;
    let more = paths.len() > limit;
    paths.truncate(limit);
    if backward {
        paths.reverse();
    }

    let mut owners = connection
        .prepare(&format!(
            "WITH current_owners AS (
                SELECT memo_id AS owner FROM attachment_ref WHERE relative_path = ?1
                ORDER BY memo_id LIMIT ?2
             ), history_owners AS (
                SELECT memo_id || '@r' || revision AS owner FROM history_attachment_ref h
                WHERE relative_path = ?1 AND {retained}
                ORDER BY memo_id, revision LIMIT ?2
             )
             SELECT owner FROM current_owners UNION ALL SELECT owner FROM history_owners LIMIT ?2"
        ))
        .map_err(|error| from_sqlite(&error))?;
    let items = paths
        .into_iter()
        .map(|path| {
            let sampled = owners
                .query_map(params![path, 16, retention], |row| row.get(0))
                .map_err(|error| from_sqlite(&error))?
                .collect::<Result<Vec<_>, _>>()
                .map_err(|error| from_sqlite(&error))?;
            Ok(AttachmentBrowserRow {
                relative_path: lomo_core::RelativeWorkspacePath::parse(&path)?,
                owners: sampled,
            })
        })
        .collect::<Result<Vec<_>, lomo_core::LomoError>>()?;
    let previous = items.first().and_then(|row| {
        (if backward { more } else { edge.is_some() }).then(|| row.relative_path.clone())
    });
    let next = items.last().and_then(|row| {
        (if backward { edge.is_some() } else { more }).then(|| row.relative_path.clone())
    });
    Ok(AttachmentBrowserPage {
        items,
        previous,
        next,
    })
}

/// Reads one verified fingerprint per durable document for synchronization.
pub fn sync_document_fingerprints(
    connection: &Connection,
) -> Result<Vec<(String, String)>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare(
            "SELECT source_path,MIN(file_fingerprint),MAX(file_fingerprint) FROM memo \
             WHERE pending_operation_id IS NULL GROUP BY source_path ORDER BY source_path",
        )
        .map_err(|error| from_sqlite(&error))?;
    let rows = statement
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
            ))
        })
        .map_err(|error| from_sqlite(&error))?;
    rows.map(|row| {
        let (path, first, last) = row.map_err(|error| from_sqlite(&error))?;
        if first != last {
            return Err(corruption(
                "inconsistent_source_document_fingerprint",
                "sync source rows disagree",
            ));
        }
        Ok((path, first))
    })
    .collect()
}

/// Resolves the memo owning a durable history record by its content-addressed record id.
///
/// # Errors
///
/// Storage errors when the projection cannot be read.
pub fn history_record_owner(
    connection: &Connection,
    record_id: &str,
) -> Result<Option<String>, lomo_core::LomoError> {
    connection
        .query_row(
            "SELECT memo_id FROM revision_index WHERE history_record_id=?1 \
             ORDER BY memo_id LIMIT 1",
            [record_id],
            |row| row.get(0),
        )
        .optional()
        .map_err(|err| from_sqlite(&err))
}

/// Memo identities currently carrying a durable trash record.
///
/// # Errors
///
/// Storage errors when the projection cannot be read.
pub fn trashed_memo_ids(connection: &Connection) -> Result<BTreeSet<String>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare("SELECT memo_id FROM memo_trash ORDER BY memo_id")
        .map_err(|err| from_sqlite(&err))?;
    let rows = statement
        .query_map([], |row| row.get::<_, String>(0))
        .map_err(|err| from_sqlite(&err))?;
    let mut out = BTreeSet::new();
    for row in rows {
        out.insert(row.map_err(|err| from_sqlite(&err))?);
    }
    Ok(out)
}

/// Committed `memo_pin` rows keyed by memo identity.
///
/// Pin rows are app-private projection state: the incremental reconcile carries one forward
/// for exactly the identities durable state never answers for — the same rows
/// `copy_saf_private_state` copies into a materialized projection when the identity sits
/// outside `attested_ids`.
///
/// # Errors
///
/// Storage errors when the projection cannot be read.
pub fn pinned_memo_timestamps(
    connection: &Connection,
) -> Result<BTreeMap<String, i64>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare("SELECT memo_id,pinned_at_ms FROM memo_pin ORDER BY memo_id")
        .map_err(|err| from_sqlite(&err))?;
    let rows = statement
        .query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })
        .map_err(|err| from_sqlite(&err))?;
    let mut out = BTreeMap::new();
    for row in rows {
        let (memo_id, pinned_at_ms) = row.map_err(|err| from_sqlite(&err))?;
        out.insert(memo_id, pinned_at_ms);
    }
    Ok(out)
}

/// Memo identities currently carrying a durable purge tombstone.
///
/// # Errors
///
/// Storage errors when the projection cannot be read.
pub fn purged_memo_ids(connection: &Connection) -> Result<BTreeSet<String>, lomo_core::LomoError> {
    let mut statement = connection
        .prepare("SELECT memo_id FROM purged_memo ORDER BY memo_id")
        .map_err(|err| from_sqlite(&err))?;
    let rows = statement
        .query_map([], |row| row.get::<_, String>(0))
        .map_err(|err| from_sqlite(&err))?;
    let mut out = BTreeSet::new();
    for row in rows {
        out.insert(row.map_err(|err| from_sqlite(&err))?);
    }
    Ok(out)
}

/// Source document paths for the given memo identities, including trashed rows.
///
/// # Errors
///
/// Storage errors when the projection cannot be read.
pub fn memo_source_path(
    connection: &Connection,
    memo_id: &str,
) -> Result<Option<String>, lomo_core::LomoError> {
    connection
        .query_row(
            "SELECT source_path FROM memo WHERE memo_id=?1",
            [memo_id],
            |row| row.get(0),
        )
        .optional()
        .map_err(|err| from_sqlite(&err))
}
