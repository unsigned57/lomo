//! Black-box Rust core driver over `lomo-application`, `lomo-sync`, `lomo-lan`, and `lomo-platform-fs`.
//!
//! Never imports internal storage, workspace, or core crates directly.

use std::{
    collections::BTreeSet,
    fmt, fs,
    io::Read as _,
    path::{Path, PathBuf},
    sync::Arc,
};

use anyhow::{Context, Result, anyhow, bail, ensure};
use lomo_application::{
    CapabilityToken, CreateMemoRequest, DeleteMemoRequest, EmptyTrashRequest, MemoFilters,
    MemoQuery, MemoSnapshot, MemoSort, MemoVersion, OperationId, PageSize, PinMemoRequest,
    PinPolicy, RelativeWorkspacePath, RestoreRevisionRequest, SearchMode, SearchOutcome,
    SearchRequest, StatisticsSnapshot, TagSelectionMode, TrashAction, TrashMemoRequest,
    UpdateMemoRequest, WorkspaceRootId, WorkspaceSession, WorkspaceSessionConfig,
    archive_cmd::ArchiveVolumeSource, calendar::DateFormat, load_or_mint_workspace_generation,
    load_workspace_generation, restore_archive_volumes_with_control,
};
use lomo_platform_fs::{FsPlatformActionExecutor, PlatformActionExecutor};
use tempfile::TempDir;

use crate::driver::{
    IncomingShare, ObservedMemo, ObservedTask, SyncOutcome, SystemDriver, TargetKind,
    WorkspaceOperations,
};

mod nearby;
mod sync;
use sync::RemoteSyncContext;

/// Real in-process driver exercising the top-level public Rust application and sync facades.
pub struct CoreDriver {
    sandbox: TempDir,
    workspace_path: PathBuf,
    config: WorkspaceSessionConfig,
    executor: Arc<dyn PlatformActionExecutor>,
    session: Option<WorkspaceSession>,
    op_counter: u64,
    search_epoch: u64,
    remote: Option<RemoteSyncContext>,
}

impl fmt::Debug for CoreDriver {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("CoreDriver")
            .field("workspace_path", &self.workspace_path)
            .field("op_counter", &self.op_counter)
            .field("has_remote", &self.remote.is_some())
            .finish_non_exhaustive()
    }
}

impl CoreDriver {
    /// Opens a fresh isolated workspace backed by real filesystem I/O and private control state.
    ///
    /// # Errors
    /// Propagates filesystem or workspace session initialization failures.
    pub fn open_empty() -> Result<Self> {
        let sandbox = tempfile::tempdir().context("create BDD workspace tempdir")?;
        let workspace_path = mkdir(sandbox.path(), "notes")?;
        let state_dir = mkdir(sandbox.path(), "state")?;
        let cache_dir = mkdir(sandbox.path(), "cache")?;
        let runtime_dir = mkdir(sandbox.path(), "runtime")?;
        let exchange_dir = mkdir(sandbox.path(), "exchange")?;
        let media_stage_root = exchange_dir.join("media-stage");

        let fs_executor = FsPlatformActionExecutor::new(&exchange_dir)
            .map_err(|error| anyhow!("create FsPlatformActionExecutor: {error}"))?;
        let capability = CapabilityToken::parse("bdd-core-notes")
            .map_err(|error| anyhow!("parse capability token: {error}"))?;
        fs_executor
            .bind_root(capability.clone(), &workspace_path)
            .map_err(|error| anyhow!("bind workspace root: {error}"))?;
        let executor: Arc<dyn PlatformActionExecutor> = Arc::new(fs_executor);

        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: load_or_mint_workspace_generation(&state_dir)?,
            time_zone: "UTC".to_owned(),
            date_format: DateFormat::default(),
            state_dir,
            cache_dir,
            runtime_dir,
            exchange_dir,
            media_stage_root,
        };

        let session = WorkspaceSession::open(config.clone(), Arc::clone(&executor))
            .map_err(|error| anyhow!("open WorkspaceSession: {error}"))?;

        Ok(Self {
            sandbox,
            workspace_path,
            config,
            executor,
            session: Some(session),
            op_counter: 0,
            search_epoch: 0,
            remote: None,
        })
    }

    fn session(&self) -> Result<&WorkspaceSession> {
        self.session
            .as_ref()
            .context("workspace session is currently closed")
    }

    fn next_operation_id(&mut self, prefix: &str) -> Result<OperationId> {
        self.op_counter += 1;
        OperationId::parse(&format!("bdd-{prefix}-{}", self.op_counter))
            .map_err(|error| anyhow!("parse operation id: {error}"))
    }

    fn create_at(&mut self, content: &str, chronology_epoch_ms: Option<i64>) -> Result<()> {
        let operation_id = self.next_operation_id("create")?;
        self.session()?
            .create_memo(CreateMemoRequest {
                operation_id,
                relative_path: None,
                time_token: None,
                content: content.to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms,
                date_format: None,
                timestamp_format: None,
            })
            .map_err(|error| anyhow!("create memo: {error}"))?;
        self.settle()
    }

    fn query_snapshots(&self, filters: MemoFilters) -> Result<Vec<MemoSnapshot>> {
        let session = self.session()?;
        let query = MemoQuery {
            search_text: None,
            filters,
            sort: MemoSort::default(),
        };
        let limit = PageSize::new(100)?;
        let mut cursor = None;
        let mut snapshots = Vec::new();
        let mut seen = BTreeSet::new();
        loop {
            let page = session
                .query_memos_page(&query, None, cursor.as_ref(), limit)
                .context("list memos")?;
            ensure!(
                page.next_cursor.is_none() || !page.items.is_empty(),
                "list cursor did not advance"
            );
            for summary in page.items {
                let id = summary.memo_id;
                ensure!(seen.insert(id.clone()), "duplicate memo {id} in listing");
                snapshots.push(
                    session
                        .projected_memo(&id)?
                        .with_context(|| format!("listed memo {id} is missing"))?,
                );
            }
            cursor = page.next_cursor;
            if cursor.is_none() {
                break;
            }
        }
        Ok(snapshots)
    }

    fn find_unique_snapshot(
        &self,
        filters: MemoFilters,
        snippet: &str,
        lane: &str,
    ) -> Result<MemoSnapshot> {
        let snapshots = self.query_snapshots(filters)?;
        let matches: Vec<MemoSnapshot> = snapshots
            .into_iter()
            .filter(|snapshot| snapshot.body.contains(snippet))
            .collect();
        match matches.as_slice() {
            [single] => Ok(single.clone()),
            [] => bail!("no {lane} memo matched `{snippet}`"),
            _ => bail!(
                "ambiguous {lane} memo selector `{snippet}` matched {} memos",
                matches.len()
            ),
        }
    }

    fn settle(&self) -> Result<()> {
        self.session()?
            .settle_workspace()
            .map_err(|error| anyhow!("settle workspace writes: {error}"))
    }

    fn list_visible_memos_ref(&self) -> Result<Vec<ObservedMemo>> {
        let snapshots = self.query_snapshots(MemoFilters::default())?;
        Ok(snapshots
            .into_iter()
            .map(|snapshot| ObservedMemo {
                content: snapshot.body,
                pinned: snapshot.summary.is_pinned,
            })
            .collect())
    }

    fn list_trash_memos_ref(&self) -> Result<Vec<ObservedMemo>> {
        let snapshots = self.query_snapshots(MemoFilters {
            trash_only: true,
            ..MemoFilters::default()
        })?;
        Ok(snapshots
            .into_iter()
            .map(|snapshot| ObservedMemo {
                content: snapshot.body,
                pinned: snapshot.summary.is_pinned,
            })
            .collect())
    }

    fn search_with_mode(&mut self, query: &str, mode: SearchMode) -> Result<Vec<ObservedMemo>> {
        self.search_epoch += 1;
        let page_size = PageSize::new(50).map_err(|error| anyhow!("page size: {error}"))?;
        let mut request = SearchRequest {
            query_epoch: self.search_epoch,
            mode,
            text: query.to_owned(),
            filters: MemoFilters::default(),
            sort: MemoSort::default(),
            cursor: None,
            anchor: None,
            backward: false,
            page_size,
        };
        let session = self.session()?;
        let mut seen = BTreeSet::new();
        let mut results = Vec::new();
        loop {
            let page = match session
                .search(&request)
                .with_context(|| format!("search memos {query}"))?
            {
                SearchOutcome::Ready(page) => page,
                SearchOutcome::Discarded {
                    query_epoch,
                    active_epoch,
                } => {
                    bail!("search epoch {query_epoch} discarded by active epoch {active_epoch}")
                }
            };
            ensure!(
                page.next_cursor.is_none() || !page.items.is_empty(),
                "search cursor did not advance"
            );
            for hit in page.items {
                ensure!(
                    seen.insert(hit.memo_id.clone()),
                    "duplicate search hit {}",
                    hit.memo_id
                );
                let snapshot = session
                    .projected_memo(&hit.memo_id)?
                    .with_context(|| format!("search hit {} is missing", hit.memo_id))?;
                results.push(ObservedMemo {
                    content: snapshot.body,
                    pinned: snapshot.summary.is_pinned,
                });
            }
            let Some(next) = page.next_cursor else {
                ensure!(
                    u64::try_from(results.len())? == page.total,
                    "incomplete results for {query}"
                );
                break;
            };
            request.cursor = Some(next);
        }
        Ok(results)
    }
}

impl SystemDriver for CoreDriver {
    fn target_kind(&self) -> TargetKind {
        TargetKind::Core
    }

    fn create_memo(&mut self, content: &str) -> Result<()> {
        self.create_at(content, None)
    }

    fn edit_memo(&mut self, original_snippet: &str, new_content: &str) -> Result<()> {
        let target =
            self.find_unique_snapshot(MemoFilters::default(), original_snippet, "active")?;
        let version = MemoVersion::try_from(&target.summary)
            .map_err(|error| anyhow!("memo version: {error}"))?;
        let operation_id = self.next_operation_id("edit")?;
        self.session()?
            .update_memo(UpdateMemoRequest {
                operation_id,
                version,
                content: new_content.to_owned(),
                pending_promotes: Vec::new(),
            })
            .map_err(|error| anyhow!("update memo: {error}"))?;
        self.settle()
    }

    fn pin_memo(&mut self, snippet: &str, pinned: bool) -> Result<()> {
        let target = self.find_unique_snapshot(MemoFilters::default(), snippet, "active")?;
        let version = MemoVersion::try_from(&target.summary)
            .map_err(|error| anyhow!("memo version: {error}"))?;
        let operation_id = self.next_operation_id("pin")?;
        let policy = if pinned {
            PinPolicy::Pinned { at_ms: None }
        } else {
            PinPolicy::Unpinned
        };
        let request = PinMemoRequest::new(operation_id, version.id, policy)
            .map_err(|error| anyhow!("build pin request: {error}"))?;
        self.session()?
            .pin_memo(request)
            .map_err(|error| anyhow!("pin memo: {error}"))?;
        self.settle()
    }

    fn delete_memo(&mut self, snippet: &str) -> Result<()> {
        let target = self.find_unique_snapshot(MemoFilters::default(), snippet, "active")?;
        let version = MemoVersion::try_from(&target.summary)
            .map_err(|error| anyhow!("memo version: {error}"))?;
        let operation_id = self.next_operation_id("delete")?;
        self.session()?
            .delete_memo(DeleteMemoRequest {
                operation_id,
                version,
                trashed_at_ms: None,
            })
            .map_err(|error| anyhow!("delete memo: {error}"))?;
        self.settle()
    }

    fn restore_memo_from_trash(&mut self, snippet: &str) -> Result<()> {
        let filters = MemoFilters {
            trash_only: true,
            ..MemoFilters::default()
        };
        let target = self.find_unique_snapshot(filters, snippet, "trashed")?;
        let version = MemoVersion::try_from(&target.summary)
            .map_err(|error| anyhow!("trash memo version: {error}"))?;
        let operation_id = self.next_operation_id("restore")?;
        self.session()?
            .apply_trash_action(&TrashMemoRequest {
                operation_id,
                version,
                action: TrashAction::Restore,
            })
            .map_err(|error| anyhow!("restore memo from trash: {error}"))?;
        self.settle()
    }

    fn empty_trash(&mut self) -> Result<u64> {
        let operation_id = self.next_operation_id("empty-trash")?;
        let mut never_cancelled = || false;
        let result = self
            .session()?
            .empty_trash(&EmptyTrashRequest { operation_id }, &mut never_cancelled)
            .map_err(|error| anyhow!("empty trash: {error}"))?;
        self.settle()?;
        Ok(result.removed)
    }

    fn list_visible_memos(&mut self) -> Result<Vec<ObservedMemo>> {
        self.list_visible_memos_ref()
    }

    fn list_trash_memos(&mut self) -> Result<Vec<ObservedMemo>> {
        self.list_trash_memos_ref()
    }

    fn search_memos(&mut self, query: &str) -> Result<Vec<ObservedMemo>> {
        self.search_with_mode(query, SearchMode::Fulltext)
    }

    fn fuzzy_search_memos(&mut self, query: &str) -> Result<Vec<ObservedMemo>> {
        self.search_with_mode(query, SearchMode::Fuzzy)
    }

    fn visit_surface_and_return(&mut self, _surface: &str) -> Result<()> {
        bail!("drawer navigation requires a UI target")
    }

    fn clear_search(&mut self) -> Result<()> {
        Ok(())
    }

    fn filter_by_tag(&mut self, tag: &str) -> Result<Vec<ObservedMemo>> {
        let filters = MemoFilters {
            tag: Some(tag.trim_start_matches('#').to_owned()),
            tag_selection: TagSelectionMode::Subtree,
            ..MemoFilters::default()
        };
        let snapshots = self.query_snapshots(filters)?;
        Ok(snapshots
            .into_iter()
            .map(|snapshot| ObservedMemo {
                content: snapshot.body,
                pinned: snapshot.summary.is_pinned,
            })
            .collect())
    }

    fn clear_tag_filter(&mut self) -> Result<()> {
        Ok(())
    }

    fn restore_previous_revision(&mut self, snippet: &str) -> Result<()> {
        let snapshot = self.find_unique_snapshot(MemoFilters::default(), snippet, "active")?;
        let version = MemoVersion::try_from(&snapshot.summary)
            .map_err(|error| anyhow!("memo version: {error}"))?;
        let history = self
            .session()?
            .list_history(&version.id, None, 20)
            .map_err(|error| anyhow!("list history for `{snippet}`: {error}"))?;
        let previous = history
            .items
            .iter()
            .find(|item| item.content != snapshot.body)
            .with_context(|| format!("no earlier history revision recorded for `{snippet}`"))?;
        let operation_id = self.next_operation_id("restore-revision")?;
        self.session()?
            .restore_revision(RestoreRevisionRequest {
                operation_id,
                version,
                record_id: previous.record_id.clone(),
            })
            .map_err(|error| anyhow!("restore revision for `{snippet}`: {error}"))?;
        self.settle()
    }

    fn visit_settings_and_return(&mut self) -> Result<()> {
        // The Core equivalent of returning to the feed is resuming the persisted session.
        self.reopen()
    }

    fn statistics_active_memo_count(&mut self) -> Result<usize> {
        let today = self.session()?.current_workspace_date()?;
        let stats = self
            .session()?
            .statistics(&StatisticsSnapshot::new(&self.config.time_zone, today))?;
        usize::try_from(stats.total_memos).context("active memo count overflows usize")
    }

    fn open_search_and_leave_with_back(
        &mut self,
        _query: &str,
        _use_toolbar_back: bool,
    ) -> Result<()> {
        bail!("search back navigation is an @android UI scenario")
    }

    fn list_tasks(&mut self) -> Result<Vec<ObservedTask>> {
        let items = self
            .session()?
            .list_tasks()
            .map_err(|error| anyhow!("list tasks: {error}"))?;
        Ok(items
            .into_iter()
            .map(|item| ObservedTask {
                text: item.text,
                done: item.done,
            })
            .collect())
    }

    fn toggle_task(&mut self, task_text: &str) -> Result<()> {
        let items = self
            .session()?
            .list_tasks()
            .map_err(|error| anyhow!("list tasks for toggle: {error}"))?;
        let matched: Vec<_> = items
            .into_iter()
            .filter(|item| item.text.contains(task_text))
            .collect();
        let target = match matched.as_slice() {
            [single] => single.target.clone(),
            [] => bail!("no task matched `{task_text}`"),
            _ => bail!(
                "ambiguous task selector `{task_text}` matched {} tasks",
                matched.len()
            ),
        };
        let operation_id = self.next_operation_id("toggle-task")?;
        self.session()?
            .toggle_task(operation_id, target)
            .map_err(|error| anyhow!("toggle task `{task_text}`: {error}"))?;
        self.settle()
    }

    fn reopen(&mut self) -> Result<()> {
        self.settle()?;
        self.session.take();
        self.config.workspace_generation = load_workspace_generation(&self.config.state_dir)?;
        let files = FsPlatformActionExecutor::new(&self.config.exchange_dir)?;
        files.bind_root(self.config.capability.clone(), &self.workspace_path)?;
        self.executor = Arc::new(files);
        let reopened = WorkspaceSession::open(self.config.clone(), Arc::clone(&self.executor))
            .map_err(|error| anyhow!("reopen WorkspaceSession: {error}"))?;
        self.session = Some(reopened);
        Ok(())
    }

    fn workspace_markdown_concat(&self) -> Result<String> {
        let mut files = Vec::new();
        collect_markdown_files(&self.workspace_path, &mut files)?;
        files.sort();
        let mut combined = String::new();
        for file in files {
            let text =
                fs::read_to_string(&file).with_context(|| format!("read {}", file.display()))?;
            combined.push_str(&text);
            combined.push('\n');
        }
        Ok(combined)
    }

    fn workspace_operations(&mut self) -> Result<&mut dyn WorkspaceOperations> {
        Ok(self)
    }

    fn dump_diagnostics(&mut self, dir: &Path) -> Result<()> {
        let markdown = self
            .workspace_markdown_concat()
            .unwrap_or_else(|error| format!("<markdown diagnostics unavailable: {error}>"));
        fs::write(dir.join("workspace_markdown.txt"), markdown)
            .context("write workspace markdown diagnostics")?;
        let visible = self
            .list_visible_memos_ref()
            .map(|rows| rows.into_iter().map(|row| row.content).collect::<Vec<_>>());
        let trash = self
            .list_trash_memos_ref()
            .map(|rows| rows.into_iter().map(|row| row.content).collect::<Vec<_>>());
        let remote_docs = self
            .remote
            .as_ref()
            .map(RemoteSyncContext::list_paths)
            .transpose();
        let summary = serde_json::json!({
            "target": "core",
            "workspace_path": self.workspace_path,
            "visible_memos": visible.map_err(|error| error.to_string()),
            "trash_memos": trash.map_err(|error| error.to_string()),
            "remote_documents": remote_docs.map_err(|error| error.to_string()),
        });
        fs::write(
            dir.join("state.json"),
            serde_json::to_vec_pretty(&summary).context("serialize BDD diagnostics")?,
        )
        .context("write state diagnostics")
    }
}

const LEGACY_BACKUP: &str = concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/../../fixtures/archive/legacy-workspace-v2.zip.fixture"
);

impl WorkspaceOperations for CoreDriver {
    fn create_dated_memo(&mut self, date: &str, time: &str, content: &str) -> Result<()> {
        let at = lomo_application::calendar::memo_chronology(date, time, "UTC")?;
        self.create_at(content, Some(at))
    }

    fn monthly_review(&self, recent_first: bool, zone: &str) -> Result<Vec<String>> {
        use lomo_application::{MemoQueryStart, MemoSortField, SortDirection};

        let session = self.session()?;
        let query = MemoQuery {
            search_text: None,
            filters: MemoFilters::default(),
            sort: MemoSort {
                field: MemoSortField::ReviewMonth,
                direction: if recent_first {
                    SortDirection::Descending
                } else {
                    SortDirection::Ascending
                },
                seed: 42,
                time_zone: zone.to_owned(),
            },
        };
        let one = PageSize::new(1)?;
        let mut page = session.query_memos_page(&query, None, None, one)?;
        let mut result = Vec::new();
        let mut seen = BTreeSet::new();
        loop {
            let [item] = page.items.as_slice() else {
                bail!("expected one review item per page")
            };
            ensure!(seen.insert(item.memo_id.clone()), "repeated a review item");
            result.push(
                session
                    .projected_memo(&item.memo_id)?
                    .context("missing review memo")?
                    .body,
            );
            if let Some(back) = &page.prev_cursor {
                let previous = session.query_memos_starting_at(
                    &query,
                    None,
                    MemoQueryStart::Before(back),
                    one,
                )?;
                let prior = result
                    .iter()
                    .rev()
                    .nth(1)
                    .context("unexpected previous page")?;
                let [row] = previous.items.as_slice() else {
                    bail!("lost previous review page")
                };
                ensure!(
                    &session
                        .projected_memo(&row.memo_id)?
                        .context("missing prior memo")?
                        .body
                        == prior,
                    "review changed while paging backwards"
                );
            } else {
                ensure!(result.len() == 1, "lost backward review cursor");
            }
            let Some(next) = &page.next_cursor else { break };
            page = session.query_memos_page(&query, None, Some(next), one)?;
        }
        let full = session.list_memos(&query)?;
        ensure!(
            full.next_cursor.is_none() && full.items.len() == result.len(),
            "incomplete review"
        );
        for (row, body) in full.items.iter().zip(&result) {
            ensure!(
                &session
                    .projected_memo(&row.memo_id)?
                    .context("missing full review item")?
                    .body
                    == body,
                "page size changed the seeded review order"
            );
        }
        Ok(result)
    }

    fn receive_share(&self, action: IncomingShare<'_>) -> Result<()> {
        nearby::drive(self, action)
    }

    fn restore_legacy_zip(&mut self, damaged: bool) -> Result<()> {
        self.settle()?;
        let archive = self.sandbox.path().join("legacy.zip");
        let mut bytes = fs::read(LEGACY_BACKUP)?;
        if damaged {
            bytes.truncate(bytes.len() / 2);
        }
        fs::write(&archive, bytes)?;
        let staging = self.sandbox.path().join("restore-staging");
        self.session()?
            .import_archive(&self.workspace_path, &archive, &staging)
            .context("restore v2 backup")?;
        Ok(())
    }

    fn verify_restored_file(&self, relative: &str) -> Result<()> {
        let path = RelativeWorkspacePath::parse(relative)?;
        let mut archive = zip::ZipArchive::new(fs::File::open(LEGACY_BACKUP)?)?;
        let mut expected = Vec::new();
        archive.by_name(path.as_str())?.read_to_end(&mut expected)?;
        let actual = fs::read(self.workspace_path.join(path.as_str()))?;
        ensure!(
            !expected.is_empty() && expected == actual,
            "restored attachment differs: {relative}"
        );
        Ok(())
    }

    fn set_remote_available(&self, available: bool) -> Result<()> {
        self.remote_server()?.server.set_available(available);
        Ok(())
    }

    fn verify_published_markdown(&self) -> Result<()> {
        let mut files = Vec::new();
        collect_markdown_files(&self.workspace_path, &mut files)?;
        ensure!(!files.is_empty(), "no local Markdown files to publish");
        for file in files {
            let path = file
                .strip_prefix(&self.workspace_path)?
                .to_str()
                .context("non-UTF8 workspace path")?
                .replace('\\', "/");
            let body = self
                .read_remote_document(&path)?
                .with_context(|| format!("missing remote `{path}`"))?;
            ensure!(
                body == fs::read_to_string(&file)?,
                "remote content differs for `{path}`"
            );
        }
        Ok(())
    }

    fn export_and_restore_archive(&mut self) -> Result<()> {
        self.settle()?;
        // The last restore may be the live workspace. Each round trip owns a fresh root
        // under the scenario sandbox so a second export cannot remove its own input.
        let round_trip = TempDir::new_in(self.sandbox.path())?.keep();
        let archive_dir = round_trip.join("archive-export");
        let restored_dir = round_trip.join("archive-restored");
        self.session()?
            .export_archive_volumes(
                &archive_dir,
                None,
                ArchiveVolumeSource::PlatformExchange,
                true,
            )
            .map_err(|error| anyhow!("export archive volumes: {error}"))?;
        restore_archive_volumes_with_control(&archive_dir, &restored_dir)
            .map_err(|error| anyhow!("restore archive volumes with control: {error}"))?;

        self.session.take();
        let new_workspace = restored_dir.join("workspace");
        let new_state = restored_dir.join("private");
        let new_cache = mkdir(&round_trip, "restored-cache")?;
        let new_runtime = mkdir(&round_trip, "restored-runtime")?;
        let new_exchange = mkdir(&round_trip, "restored-exchange")?;
        let new_media_stage = new_exchange.join("media-stage");

        let fs_executor = FsPlatformActionExecutor::new(&new_exchange)
            .map_err(|error| anyhow!("create restored FsPlatformActionExecutor: {error}"))?;
        let capability = CapabilityToken::parse("bdd-restored-notes")
            .map_err(|error| anyhow!("parse restored capability: {error}"))?;
        fs_executor
            .bind_root(capability.clone(), &new_workspace)
            .map_err(|error| anyhow!("bind restored workspace root: {error}"))?;
        let executor: Arc<dyn PlatformActionExecutor> = Arc::new(fs_executor);

        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: load_or_mint_workspace_generation(&new_state)?,
            time_zone: "UTC".to_owned(),
            date_format: DateFormat::default(),
            state_dir: new_state,
            cache_dir: new_cache,
            runtime_dir: new_runtime,
            exchange_dir: new_exchange,
            media_stage_root: new_media_stage,
        };
        let session = WorkspaceSession::open(config.clone(), Arc::clone(&executor))
            .map_err(|error| anyhow!("open restored WorkspaceSession: {error}"))?;
        self.workspace_path = new_workspace;
        self.config = config;
        self.executor = executor;
        self.session = Some(session);
        Ok(())
    }

    fn configure_remote_sync(&mut self, provider: &str) -> Result<()> {
        self.remote = Some(RemoteSyncContext::start(provider)?);
        Ok(())
    }

    fn write_remote_document(&mut self, relative_path: &str, content: &str) -> Result<()> {
        self.remote_server()?.write_document(relative_path, content)
    }

    fn overwrite_first_synced_remote_document(&mut self, content: &str) -> Result<()> {
        let mut paths = self.list_remote_documents()?;
        paths.retain(|path| {
            Path::new(path)
                .extension()
                .is_some_and(|ext| ext.eq_ignore_ascii_case("md"))
        });
        let [target] = paths.as_slice() else {
            bail!("expected exactly one synced Markdown document, found {paths:?}");
        };
        self.write_remote_document(target, content)
    }

    fn read_remote_document(&self, relative_path: &str) -> Result<Option<String>> {
        self.remote_server()?.read_document(relative_path)
    }

    fn list_remote_documents(&self) -> Result<Vec<String>> {
        self.remote_server()?.list_paths()
    }

    fn sync_with_remote(&mut self) -> Result<SyncOutcome> {
        self.settle()?;
        self.remote_server()?
            .sync(self.session()?, &self.sync_paths())
    }

    fn baseline_contains(&self, relative_path: &str) -> Result<bool> {
        Ok(lomo_sync::read_baseline_under(&self.sync_paths(), None)?
            .get(relative_path)
            .is_some())
    }

    fn has_open_conflict(&self) -> Result<bool> {
        let paths = self.sync_paths();
        let mut cursor = 0;
        loop {
            let page = lomo_sync::list_sync_conflicts(&paths, cursor, 100)?;
            if page
                .items
                .iter()
                .any(|item| item.status == lomo_sync::ConflictPathStatus::Open)
            {
                return Ok(true);
            }
            let Some(next) = page.next_cursor else {
                return Ok(false);
            };
            ensure!(next > cursor, "conflict paging stalled");
            cursor = next;
        }
    }
}

fn mkdir(parent: &Path, name: &str) -> Result<PathBuf> {
    let path = parent.join(name);
    fs::create_dir_all(&path).with_context(|| format!("create {}", path.display()))?;
    Ok(path)
}

fn collect_markdown_files(dir: &Path, out: &mut Vec<PathBuf>) -> Result<()> {
    if !dir.exists() {
        return Ok(());
    }
    for entry in fs::read_dir(dir).with_context(|| format!("read {}", dir.display()))? {
        let path = entry?.path();
        if path
            .file_name()
            .is_some_and(|name| name == ".trash" || name == ".lomo")
        {
            continue;
        }
        if path.is_dir() {
            collect_markdown_files(&path, out)?;
        } else if path.extension().and_then(|ext| ext.to_str()) == Some("md") {
            out.push(path);
        }
    }
    Ok(())
}
