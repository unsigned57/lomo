//! Task items are projected from Markdown task lists; completion writes through shared transactions.

use std::{collections::BTreeMap, sync::Arc};

use lomo_core::{LomoError, OperationId, PageSize};
use lomo_store::{MemoFilters, MemoQuery, MemoQueryStart, MemoSummary, PageCursor};

use crate::{
    error::{storage, validation},
    paging::{NEVER_CANCELLED, collect_summaries, verify_summary_version},
    session::{MemoEdit, WorkspaceSession, update_result},
    transaction::payload_digest,
    types::{MemoVersion, UpdateMemoResult},
};

/// The exact rendered marker and the committed version the user saw.
#[derive(Clone, Debug, Eq, PartialEq, serde::Serialize)]
pub struct TaskTarget {
    pub version: MemoVersion,
    pub start: u64,
    pub end: u64,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct TaskItem {
    pub target: TaskTarget,
    pub line_index: u32,
    pub done: bool,
    pub text: String,
    pub source_path: String,
}

/// One memo's task rows, reused only while its complete source/version key matches.
/// The projection stores rows once; the public list is materialized in current query order.
pub struct TaskMemoProjection {
    summary: MemoSummary,
    pub items: Vec<TaskItem>,
}

impl TaskMemoProjection {
    fn matches(&self, summary: &MemoSummary) -> bool {
        self.summary.memo_id == summary.memo_id
            && self.summary.source_path == summary.source_path
            && self.summary.content_revision == summary.content_revision
            && self.summary.file_fingerprint == summary.file_fingerprint
    }
}

/// Tasks belonging to one bounded slice of todo-bearing memos.
pub struct TaskPage {
    pub items: Vec<TaskItem>,
    pub previous: Option<PageCursor>,
    pub next: Option<PageCursor>,
}

impl WorkspaceSession {
    /// Aggregates checkbox tasks from active memos.
    ///
    /// The task view is a function of one projection revision: the shared
    /// summary walk selects todo-bearing memos. Existing task rows survive unrelated
    /// commits; only new or changed memo versions hydrate and parse their bodies.
    /// The current query order and membership own the published list.
    ///
    /// # Errors
    /// Projection access failures; `stale_projection` when a commit lands
    /// between the walk and body hydration.
    pub fn list_tasks(&self) -> Result<Vec<TaskItem>, LomoError> {
        let revision = self.with_reader(lomo_store::StoreReader::high_water_revision)?;
        let cached = self
            .query_projection
            .lock()
            .map_err(|error| storage("query_projection_poisoned", error.to_string()))?
            .tasks_at(revision);
        if let Some(items) = cached {
            return Ok(items);
        }

        let start = std::time::Instant::now();
        let query = MemoQuery {
            search_text: None,
            filters: MemoFilters {
                has_todo: Some(true),
                ..MemoFilters::default()
            },
            sort: lomo_store::MemoSort::default(),
        };
        let walk = collect_summaries(self, &query, NEVER_CANCELLED)?;
        let previous: BTreeMap<_, _> = self
            .query_projection
            .lock()
            .map_err(|error| storage("query_projection_poisoned", error.to_string()))?
            .previous_task_memos()
            .map(|memo| (memo.summary.memo_id.clone(), memo))
            .collect();
        let memo_ids = walk
            .items
            .iter()
            .filter(|summary| {
                !previous
                    .get(&summary.memo_id)
                    .is_some_and(|memo| memo.matches(summary))
            })
            .map(|summary| summary.memo_id.clone())
            .collect::<Vec<_>>();
        let mut snapshots = self
            .with_reader(|store| store.get_projected_memos(&memo_ids))?
            .into_iter()
            .map(|snapshot| (snapshot.summary.memo_id.clone(), snapshot))
            .collect::<BTreeMap<_, _>>();
        let mut memos = Vec::with_capacity(walk.items.len());
        for summary in walk.items.iter() {
            if let Some(memo) = previous
                .get(&summary.memo_id)
                .filter(|memo| memo.matches(summary))
            {
                memos.push(Arc::clone(memo));
            } else {
                let snapshot = snapshots
                    .remove(&summary.memo_id)
                    .ok_or_else(|| validation("memo_not_found", "task memo disappeared"))?;
                verify_summary_version(summary, &snapshot.summary)?;
                memos.push(Arc::new(TaskMemoProjection {
                    summary: summary.clone(),
                    items: parse_tasks(summary, &snapshot.body)?,
                }));
            }
        }
        // Reused rows are still bound to this walk. Refuse a commit during either hydration
        // or reuse rather than publishing a mixed revision under the new cache key.
        let current_revision = self.with_reader(lomo_store::StoreReader::high_water_revision)?;
        if current_revision != walk.revision {
            return Err(validation(
                "stale_projection",
                "projection changed while deriving task rows",
            ));
        }
        let items = memos
            .iter()
            .flat_map(|memo| memo.items.iter().cloned())
            .collect();
        let micros = u64::try_from(start.elapsed().as_micros()).unwrap_or(u64::MAX);
        self.query_projection
            .lock()
            .map_err(|error| storage("query_projection_poisoned", error.to_string()))?
            .record_tasks(walk.revision, memos, micros, memo_ids.len());
        Ok(items)
    }

    /// Reads tasks from one bounded, revision-coupled page of active memos.
    ///
    /// # Errors
    /// Projection access, stale cursor, or source parsing failures.
    pub fn task_page(&self, start: MemoQueryStart<'_>) -> Result<TaskPage, LomoError> {
        let query = MemoQuery {
            search_text: None,
            filters: MemoFilters {
                has_todo: Some(true),
                ..MemoFilters::default()
            },
            sort: lomo_store::MemoSort::default(),
        };
        let page = self.query_memos_starting_at(&query, None, start, PageSize::new(16)?)?;
        let items = hydrate_task_page(self, &page.items, &BTreeMap::new())?
            .into_iter()
            .flatten()
            .collect();
        Ok(TaskPage {
            items,
            previous: page.prev_cursor,
            next: page.next_cursor,
        })
    }

    /// Aggregates up to `limit` checkbox tasks from active memos using a bounded page walk.
    ///
    /// Active tasks (`done == false`) are prioritized before completed tasks without hydrating or
    /// caching the full workspace task projection.
    ///
    /// # Errors
    /// Validation (`limit == 0`), projection access failures, or `stale_projection` when a commit
    /// lands during the bounded walk.
    pub fn list_tasks_limited(&self, limit: usize) -> Result<Vec<TaskItem>, LomoError> {
        if limit == 0 {
            return Err(validation(
                "invalid_task_limit",
                "task limit must be at least 1",
            ));
        }
        let revision = self.with_reader(lomo_store::StoreReader::high_water_revision)?;
        collect_limited_tasks(self, revision, limit)
    }

    /// Card, board and widget clicks all address the original rendered marker.
    ///
    /// # Errors
    /// A stale view, invalid marker or a failed durable write leaves the task unchanged.
    pub fn toggle_task(
        &self,
        operation_id: OperationId,
        target: TaskTarget,
    ) -> Result<UpdateMemoResult, LomoError> {
        target.version.validate()?;
        let digest = payload_digest(&("toggle_task", &operation_id, &target))?;
        let held = self.lock_edit(&target.version.id, false)?;
        if let Some(receipt) = self.replay(&held, &operation_id, &digest)? {
            return Ok(update_result(receipt));
        }
        let (current, _, loaded) = self.load_active_memo_for_mutation(&held, &target.version.id)?;
        target.version.check_snapshot(&current.summary)?;
        loaded.check_baseline(&target.version.fingerprint)?;
        let command = lomo_workspace::DocumentPatchCommand::ToggleTask {
            path: loaded.logical_path.clone(),
            expected_fingerprint: loaded.document.source().fingerprint().clone(),
            identity: loaded.memo(&target.version.id)?.identity().clone(),
            body_start: target.start,
            body_end: target.end,
        };
        self.commit_edit(
            &held,
            loaded,
            MemoEdit {
                operation_id,
                digest,
                version: target.version,
                command,
                pending_promotes: Vec::new(),
            },
        )
    }
}

fn parse_tasks(summary: &MemoSummary, body: &str) -> Result<Vec<TaskItem>, LomoError> {
    let source = lomo_workspace::SourceBytes::try_from_str(body)?;
    let document = lomo_workspace::project_markdown_facts(&source)?;
    let version = MemoVersion::try_from(summary)?;
    // Child tasks can precede their parent in the render facts. Index newlines once
    // and preserve that traversal order without rescanning a growing prefix per row.
    let breaks: Vec<_> = body.match_indices('\n').map(|(index, _)| index).collect();
    document
        .semantic_facts()
        .iter()
        .filter(|fact| fact.kind() == lomo_workspace::SemanticFactKind::TaskItem)
        .map(|fact| {
            let span = fact.source_span();
            let line_index = u32::try_from(breaks.partition_point(|offset| *offset < span.start()))
                .map_err(|error| validation("invalid_task_line", error.to_string()))?;
            let marker = source.slice(span)?;
            let tail = body.get(span.end()..).ok_or_else(|| {
                validation(
                    "task_action_span_out_of_bounds",
                    "task span is outside body",
                )
            })?;
            Ok(TaskItem {
                target: TaskTarget {
                    version: version.clone(),
                    start: u64::try_from(span.start()).map_err(|error| {
                        validation("task_action_span_out_of_bounds", error.to_string())
                    })?,
                    end: u64::try_from(span.end()).map_err(|error| {
                        validation("task_action_span_out_of_bounds", error.to_string())
                    })?,
                },
                line_index,
                done: marker != "[ ]",
                text: tail
                    .split_once('\n')
                    .map_or(tail, |(line, _)| line)
                    .trim()
                    .to_owned(),
                source_path: summary.source_path.clone(),
            })
        })
        .collect()
}

const LIMITED_TASK_PAGE_SIZE: u32 = 32;

fn collect_limited_tasks(
    session: &WorkspaceSession,
    revision: u64,
    limit: usize,
) -> Result<Vec<TaskItem>, LomoError> {
    let page_limit = u32::try_from(limit)
        .unwrap_or(LIMITED_TASK_PAGE_SIZE)
        .clamp(1, LIMITED_TASK_PAGE_SIZE);
    let page_size = PageSize::new(page_limit)?;

    let (mut result, pass1_cache) = collect_open_tasks_pass(session, revision, page_size, limit)?;
    let remaining = limit.saturating_sub(result.len());
    if remaining > 0 {
        let completed =
            collect_completed_tasks_pass(session, revision, page_size, remaining, &pass1_cache)?;
        result.extend(completed);
    }

    let current_revision = session.with_reader(lomo_store::StoreReader::high_water_revision)?;
    if current_revision != revision {
        return Err(validation(
            "stale_projection",
            "projection changed while deriving bounded task rows",
        ));
    }
    Ok(result)
}

type CollectedOpenPass = (Vec<TaskItem>, BTreeMap<String, Vec<TaskItem>>);

fn collect_open_tasks_pass(
    session: &WorkspaceSession,
    revision: u64,
    page_size: PageSize,
    limit: usize,
) -> Result<CollectedOpenPass, LomoError> {
    let open_query = MemoQuery {
        search_text: None,
        filters: MemoFilters {
            has_open_todo: Some(true),
            ..MemoFilters::default()
        },
        sort: lomo_store::MemoSort::default(),
    };
    let mut active = Vec::with_capacity(limit);
    let mut pass1_cache = BTreeMap::new();
    let mut cursor: Option<PageCursor> = None;

    loop {
        let (page, next_cursor) = session.with_reader(|store| {
            store.query_memo_walk_page(&open_query, cursor.as_ref(), page_size, revision)
        })?;
        if page.is_empty() {
            break;
        }
        let hydrated = hydrate_task_page(session, &page, &pass1_cache)?;
        for (summary, items) in page.iter().zip(hydrated) {
            for item in &items {
                if !item.done && active.len() < limit {
                    active.push(item.clone());
                }
            }
            if active.len() >= limit {
                return Ok((active, pass1_cache));
            }
            pass1_cache.insert(summary.memo_id.clone(), items);
        }
        match next_cursor {
            Some(next) => cursor = Some(next),
            None => break,
        }
    }
    Ok((active, pass1_cache))
}

fn collect_completed_tasks_pass(
    session: &WorkspaceSession,
    revision: u64,
    page_size: PageSize,
    remaining: usize,
    pass1_cache: &BTreeMap<String, Vec<TaskItem>>,
) -> Result<Vec<TaskItem>, LomoError> {
    let all_todo_query = MemoQuery {
        search_text: None,
        filters: MemoFilters {
            has_todo: Some(true),
            ..MemoFilters::default()
        },
        sort: lomo_store::MemoSort::default(),
    };
    let mut completed = Vec::with_capacity(remaining);
    let mut cursor: Option<PageCursor> = None;

    loop {
        let (page, next_cursor) = session.with_reader(|store| {
            store.query_memo_walk_page(&all_todo_query, cursor.as_ref(), page_size, revision)
        })?;
        if page.is_empty() {
            break;
        }
        let hydrated = hydrate_task_page(session, &page, pass1_cache)?;
        for items in hydrated {
            for item in items {
                if item.done && completed.len() < remaining {
                    completed.push(item);
                }
            }
            if completed.len() >= remaining {
                return Ok(completed);
            }
        }
        match next_cursor {
            Some(next) => cursor = Some(next),
            None => break,
        }
    }
    Ok(completed)
}

fn hydrate_task_page(
    session: &WorkspaceSession,
    page: &[MemoSummary],
    pass1_cache: &BTreeMap<String, Vec<TaskItem>>,
) -> Result<Vec<Vec<TaskItem>>, LomoError> {
    let memo_ids: Vec<String> = page
        .iter()
        .filter(|summary| !pass1_cache.contains_key(&summary.memo_id))
        .map(|summary| summary.memo_id.clone())
        .collect();
    let mut snapshots = if memo_ids.is_empty() {
        BTreeMap::new()
    } else {
        session
            .with_reader(|store| store.get_projected_memos(&memo_ids))?
            .into_iter()
            .map(|snapshot| (snapshot.summary.memo_id.clone(), snapshot))
            .collect::<BTreeMap<_, _>>()
    };

    let mut out = Vec::with_capacity(page.len());
    for summary in page {
        if let Some(items) = pass1_cache.get(&summary.memo_id) {
            out.push(items.clone());
        } else {
            let snapshot = snapshots
                .remove(&summary.memo_id)
                .ok_or_else(|| validation("memo_not_found", "task memo disappeared"))?;
            verify_summary_version(summary, &snapshot.summary)?;
            out.push(parse_tasks(summary, &snapshot.body)?);
        }
    }
    Ok(out)
}
