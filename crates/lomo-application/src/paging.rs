//! Bounded projection walks used by search, tasks, review and
//! statistics, plus the revision-keyed projection those walks feed.
//!
//! Every cached entry is a pure function of `(query fingerprint,
//! high_water_revision)`: each committed projection write bumps the revision
//! in the same transaction, so an entry is only ever served while it still
//! describes the mounted projection. Screen re-entry therefore lands on a
//! memoized walk instead of re-running SQL; a commit invalidates by key,
//! never by clock or flag.

use std::num::NonZeroUsize;
use std::sync::Arc;
use std::time::Instant;

use lomo_core::{LomoError, PageSize};
use lomo_store::{MemoQuery, MemoSummary, PageCursor, ReminderPlan, ReminderWindow, SnoozeStore};

use crate::{
    error::{cancelled, storage, validation},
    session::WorkspaceSession,
    statistics::{MemoStatistics, StatisticsSnapshot},
    tasks::{TaskItem, TaskMemoProjection},
};

/// Cancellation source for collectors that carry no supersede epoch of their
/// own — a shared walk never invents a cancel the caller did not ask for.
pub static NEVER_CANCELLED: &(dyn Fn() -> bool + Sync) = &|| false;

/// The shared-walk bound: room for every screen's distinct query shape while
/// superseded revisions evict least-recently-used first.
const SUMMARY_WALK_ENTRIES: NonZeroUsize = match NonZeroUsize::new(8) {
    Some(entries) => entries,
    None => unreachable!(),
};

/// Hard ceiling on total memo summaries retained across cached walks (~10 MiB max).
const MAX_CACHED_SUMMARY_ROWS: usize = 16_384;

/// Observable counters behind `WorkspaceSession::projection_query_stats` — the
/// receipt a screen re-entry leaves when it reuses a cached walk or rebuilds
/// after a commit.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct ProjectionQueryStats {
    /// Paged summary walks actually executed against the store.
    pub summary_walks: u64,
    /// Walks served from the cached `(query, revision)` entry.
    pub summary_hits: u64,
    /// Microseconds spent inside paged summary walks.
    pub summary_walk_micros: u64,
    /// Task-list hydrate+parse builds performed.
    pub task_builds: u64,
    /// Memo bodies hydrated while deriving task rows.
    pub task_memos_hydrated: usize,
    /// Task lists served at an unchanged revision.
    pub task_hits: u64,
    /// Microseconds spent building task views.
    pub task_build_micros: u64,
    /// Indexed reminder scans performed.
    pub reminder_builds: u64,
    /// Alarm windows served without repeating an indexed scan.
    pub reminder_hits: u64,
}

/// One collected summary walk plus the projection revision it was read at.
/// Downstream derivations (corpora and task views) must key
/// themselves by `revision`, not by a fresh read — only the walked revision is
/// proven self-consistent.
pub struct SummaryWalk {
    pub items: Arc<[MemoSummary]>,
    pub revision: u64,
}

/// The projection layer every `collect_summaries` consumer shares.
///
/// Entries are immutable snapshots keyed by the revision they were proven
/// against, so a committed write is the only invalidator and a torn read can
/// never be cached — the walk fails closed before install.
pub struct QueryProjection {
    summaries: lru::LruCache<(String, u64), Arc<[MemoSummary]>>,
    tasks: Option<(u64, Vec<Arc<TaskMemoProjection>>)>,
    reminder_window: Option<(u64, SnoozeStore, ReminderWindow)>,
    statistics: Option<(u64, StatisticsSnapshot, MemoStatistics)>,
    pub stats: ProjectionQueryStats,
}

impl QueryProjection {
    pub fn new() -> Self {
        Self {
            summaries: lru::LruCache::new(SUMMARY_WALK_ENTRIES),
            tasks: None,
            reminder_window: None,
            statistics: None,
            stats: ProjectionQueryStats::default(),
        }
    }

    fn summaries(&mut self, key: &(String, u64)) -> Option<Arc<[MemoSummary]>> {
        let hit = self.summaries.get(key).cloned()?;
        self.stats.summary_hits += 1;
        Some(hit)
    }

    fn record_summaries(&mut self, key: (String, u64), items: Arc<[MemoSummary]>, micros: u64) {
        self.stats.summary_walks += 1;
        self.stats.summary_walk_micros += micros;
        let new_revision = key.1;
        let stale_keys: Vec<(String, u64)> = self
            .summaries
            .iter()
            .filter(|(cached_key, _)| cached_key.1 != new_revision)
            .map(|(cached_key, _)| cached_key.clone())
            .collect();
        for stale_key in stale_keys {
            let _evicted = self.summaries.pop(&stale_key);
        }
        if items.len() > MAX_CACHED_SUMMARY_ROWS {
            return;
        }
        let mut total_rows: usize = self.summaries.iter().map(|(_, cached)| cached.len()).sum();
        while total_rows.saturating_add(items.len()) > MAX_CACHED_SUMMARY_ROWS {
            let Some((_, evicted)) = self.summaries.pop_lru() else {
                break;
            };
            total_rows = total_rows.saturating_sub(evicted.len());
        }
        let _evicted = self.summaries.put(key, items);
    }

    pub fn statistics_at(
        &self,
        revision: u64,
        snapshot: &StatisticsSnapshot,
    ) -> Option<MemoStatistics> {
        let (cached_revision, cached_snapshot, stats) = self.statistics.as_ref()?;
        if *cached_revision == revision && cached_snapshot == snapshot {
            Some(stats.clone())
        } else {
            None
        }
    }

    pub fn record_statistics(
        &mut self,
        revision: u64,
        snapshot: StatisticsSnapshot,
        stats: MemoStatistics,
    ) {
        self.statistics = Some((revision, snapshot, stats));
    }

    pub fn tasks_at(&mut self, revision: u64) -> Option<Vec<TaskItem>> {
        let (cached_revision, memos) = self.tasks.as_ref()?;
        if *cached_revision != revision {
            return None;
        }
        self.stats.task_hits += 1;
        Some(
            memos
                .iter()
                .flat_map(|memo| memo.items.iter().cloned())
                .collect(),
        )
    }

    pub fn previous_task_memos(&self) -> impl Iterator<Item = Arc<TaskMemoProjection>> + '_ {
        self.tasks
            .iter()
            .flat_map(|(_, memos)| memos.iter().cloned())
    }

    pub fn record_tasks(
        &mut self,
        revision: u64,
        memos: Vec<Arc<TaskMemoProjection>>,
        micros: u64,
        hydrated: usize,
    ) {
        self.stats.task_builds += 1;
        self.stats.task_memos_hydrated += hydrated;
        self.stats.task_build_micros += micros;
        self.tasks = Some((revision, memos));
    }

    pub fn reminder_plan_at(
        &mut self,
        revision: u64,
        snooze: &SnoozeStore,
        now: i64,
    ) -> Option<ReminderPlan> {
        let (stamp, previous, window) = self.reminder_window.as_ref()?;
        if *stamp != revision || previous != snooze {
            return None;
        }
        let plan = window.at(now)?;
        self.stats.reminder_hits += 1;
        Some(plan)
    }

    pub fn record_reminder_window(
        &mut self,
        revision: u64,
        snooze: SnoozeStore,
        window: ReminderWindow,
    ) {
        self.stats.reminder_builds += 1;
        self.reminder_window = Some((revision, snooze, window));
    }
}

fn projection_lock(
    session: &WorkspaceSession,
) -> Result<std::sync::MutexGuard<'_, QueryProjection>, LomoError> {
    session
        .query_projection
        .lock()
        .map_err(|error| storage("query_projection_poisoned", error.to_string()))
}

/// The collect entry every screen walk shares. `cancel` is polled at each page
/// boundary — `true` abandons the walk fail-closed before a partial result can
/// be served or cached.
///
/// # Errors
///
/// `query_walk_cancelled` (category `Cancelled`) when `cancel` fires;
/// `stale_projection` when a commit lands mid-walk, so the collected set never
/// describes one revision; projection read failures propagate.
pub fn collect_summaries(
    session: &WorkspaceSession,
    query: &MemoQuery,
    cancel: &dyn Fn() -> bool,
) -> Result<SummaryWalk, LomoError> {
    let revision = session.with_reader(lomo_store::StoreReader::high_water_revision)?;
    let key = (walk_fingerprint(query), revision);
    let cached = projection_lock(session)?.summaries(&key);
    if let Some(items) = cached {
        return Ok(SummaryWalk { items, revision });
    }

    let start = Instant::now();
    let page_size = PageSize::new(256)?;
    let mut cursor: Option<PageCursor> = None;
    let mut items = Vec::new();
    loop {
        if cancel() {
            return Err(cancelled(
                "query_walk_cancelled",
                "the paged projection walk was superseded before it completed",
            ));
        }
        let (page, next_cursor) = session.with_query_reader(query, |store| {
            store.query_memo_walk_page(query, cursor.as_ref(), page_size, revision)
        })?;
        items.extend(page);
        match next_cursor {
            Some(next) => cursor = Some(next),
            None => break,
        }
    }
    // A commit landing mid-walk makes the collected set describe no single
    // revision — reject it rather than cache a torn read.
    if revision != session.with_reader(lomo_store::StoreReader::high_water_revision)? {
        return Err(validation(
            "stale_projection",
            "projection changed while collecting; retry the query",
        ));
    }
    let micros = u64::try_from(start.elapsed().as_micros()).unwrap_or(u64::MAX);
    let items: Arc<[MemoSummary]> = Arc::from(items);
    projection_lock(session)?.record_summaries(key, Arc::clone(&items), micros);
    Ok(SummaryWalk { items, revision })
}

/// The cache key covers everything that changes the walk's row set or order —
/// filters, fulltext term, sort — so two different queries can never alias.
fn walk_fingerprint(query: &MemoQuery) -> String {
    format!(
        "walk|{}|{}|{:?}",
        query.search_text.as_deref().unwrap_or(""),
        query.filters.fingerprint(),
        query.sort,
    )
}

/// Fail-closed drift guard shared by body-hydrating collectors.
///
/// A collected summary must still describe the hydrated snapshot. A content
/// rewrite between the two reads rejects the derived set instead of caching a
/// cross-revision mix; metadata-only writes (pin) leave the collected summary
/// authoritative.
pub fn verify_summary_version(
    expected: &MemoSummary,
    actual: &MemoSummary,
) -> Result<(), LomoError> {
    if expected.content_revision != actual.content_revision
        || expected.file_fingerprint != actual.file_fingerprint
    {
        return Err(validation(
            "stale_projection",
            "memo changed while collecting; retry the query",
        ));
    }
    Ok(())
}
