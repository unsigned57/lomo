//! Compare an incremental reconcile with a clean materialization of the same durable workspace.

use std::{
    collections::BTreeSet,
    fmt::Write as _,
    fs,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

use lomo_application::{
    MemoFilters, MemoQuery, MemoSort, WorkspaceSession, WorkspaceSessionConfig,
};
use lomo_core::{
    CapabilityToken, PageSize, PlatformAction, PlatformActionBatch, PlatformActionExecutor,
    PlatformBatchResult,
};
use lomo_platform_fs::FsPlatformActionExecutor;
use lomo_workspace::{
    MemoId, SourceFingerprint, TrashRecordCreate, TrashRecordV1, WorkspaceGenerationId,
    WorkspaceRootId, trash_record_relative_path, write_trash_record_atomic,
};

mod lane_authority;
mod parity_edges;
mod parity_oracle;
mod pin_authority;
mod trash_claim_widening;
mod trash_lane_closure;

struct CountingExecutor {
    inner: FsPlatformActionExecutor,
    read_paths: Mutex<Vec<String>>,
}

impl CountingExecutor {
    fn reads(&self) -> usize {
        self.read_paths.lock().expect("read paths").len()
    }
    fn reset(&self) {
        self.read_paths.lock().expect("read paths").clear();
    }
    fn paths(&self) -> Vec<String> {
        self.read_paths.lock().expect("read paths").clone()
    }
}

impl PlatformActionExecutor for CountingExecutor {
    fn execute(
        &self,
        batch: &PlatformActionBatch,
    ) -> Result<PlatformBatchResult, lomo_core::LomoError> {
        for action in batch.actions() {
            if let PlatformAction::ReadToExchange { path, .. } | PlatformAction::Read { path, .. } =
                action
            {
                self.read_paths
                    .lock()
                    .expect("read paths")
                    .push(path.as_str().to_owned());
            }
        }
        self.inner.execute(batch)
    }
}

struct Ctx {
    session: WorkspaceSession,
    workspace: PathBuf,
    state_dir: PathBuf,
    cache_dir: PathBuf,
    counting: Arc<CountingExecutor>,
    _storage: tempfile::TempDir,
}

fn open_with(
    workspace: &Path,
    src_state: Option<&Path>,
    src_cache: Option<&Path>,
) -> Result<Ctx, lomo_core::LomoError> {
    let storage = tempfile::tempdir().expect("private session storage");
    let dir = |name: &str| {
        let path = storage.path().join(name);
        fs::create_dir_all(&path).expect("session directory");
        path
    };
    let state_dir = dir("state");
    let cache_dir = dir("cache");
    let exchange_dir = dir("exchange");
    if let Some(state) = src_state {
        copy_control_db(state, &state_dir);
    }
    if let Some(cache) = src_cache {
        copy_store_db(cache, &cache_dir);
    }
    let inner = FsPlatformActionExecutor::new(&exchange_dir)?;
    let capability = CapabilityToken::parse("notes")?;
    inner.bind_root(capability.clone(), workspace)?;
    let counting = Arc::new(CountingExecutor {
        inner,
        read_paths: Mutex::default(),
    });
    let session = WorkspaceSession::open(
        WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: WorkspaceGenerationId::mint()?,
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state_dir.clone(),
            cache_dir: cache_dir.clone(),
            runtime_dir: dir("runtime"),
            exchange_dir,
            media_stage_root: dir("stage"),
        },
        Arc::<CountingExecutor>::clone(&counting),
    )?;
    Ok(Ctx {
        session,
        workspace: workspace.to_path_buf(),
        state_dir,
        cache_dir,
        counting,
        _storage: storage,
    })
}

fn open_session(workspace: &Path) -> Ctx {
    open_with(workspace, None, None).expect("open session")
}

fn fresh_oracle(workspace: &Path, state: &Path) -> Ctx {
    open_with(workspace, Some(state), None).expect("open clean projection")
}

fn assert_equivalent_to_fresh_scan(ctx: &Ctx) {
    let fresh = fresh_oracle(&ctx.workspace, &ctx.state_dir);
    assert_same_projection(&ctx.session, &fresh.session);
}

fn assert_same_projection(current: &WorkspaceSession, fresh: &WorkspaceSession) {
    for trash in [false, true] {
        let rows = summaries(current, trash);
        assert_eq!(
            rows,
            summaries(fresh, trash),
            "memo order and summaries, trash={trash}"
        );
        for summary in rows {
            let id = &summary.memo_id;
            let snapshot = |session: &WorkspaceSession| {
                session
                    .projected_memo(id)
                    .expect("read memo")
                    .expect("memo from list")
            };
            assert_eq!(snapshot(current), snapshot(fresh), "memo {id}");

            let history = |session: &WorkspaceSession| {
                let memo = MemoId::parse(id).expect("memo id");
                let mut revisions = Vec::new();
                let mut after = None;
                let mut seen = BTreeSet::new();
                loop {
                    let page = session
                        .list_history(&memo, after.as_deref(), 64)
                        .expect("history");
                    revisions.extend(page.items);
                    let Some(next) = page.next_cursor else { break };
                    assert!(seen.insert(next.clone()), "history cursor loop for {id}");
                    after = Some(next);
                }
                revisions
            };
            assert_eq!(history(current), history(fresh), "revisions of {id}");
        }
    }
    let attachments =
        |session: &WorkspaceSession| session.observe_attachments().expect("attachments");
    let sidebar = |session: &WorkspaceSession| session.sidebar_projection().expect("sidebar");
    let tasks = |session: &WorkspaceSession| session.list_tasks().expect("tasks");
    let statistics = |session: &WorkspaceSession| {
        let mut rows = session.memo_statistics_rows().expect("statistics");
        rows.sort_by(|a, b| a.memo_id.cmp(&b.memo_id));
        rows
    };
    assert_eq!(attachments(current), attachments(fresh));
    assert_eq!(sidebar(current), sidebar(fresh));
    assert_eq!(tasks(current), tasks(fresh));
    assert_eq!(statistics(current), statistics(fresh));
}

fn copy_control_db(src_state: &Path, dst_state: &Path) {
    let src_path = src_state.join("control.db");
    if !src_path.exists() {
        return;
    }
    let src = rusqlite::Connection::open(src_path).expect("open src control.db");
    let mut dst =
        rusqlite::Connection::open(dst_state.join("control.db")).expect("open dst control.db");
    let backup = rusqlite::backup::Backup::new(&src, &mut dst).expect("init control.db backup");
    backup
        .run_to_completion(100, std::time::Duration::ZERO, None)
        .expect("complete control.db backup");
}

fn copy_store_db(src_cache: &Path, dst_cache: &Path) {
    let src_sqlite = src_cache.join(".lomo-sqlite");
    let dst_sqlite = dst_cache.join(".lomo-sqlite");
    fs::create_dir_all(&dst_sqlite).expect("create dst cache sqlite dir");
    // Take the hot snapshot first. Its immutable content keys remain valid when the
    // cold snapshot is opened after it.
    for file in ["store.db", "content.db"] {
        let src = rusqlite::Connection::open(src_sqlite.join(file)).expect("source database");
        let mut dst = rusqlite::Connection::open(dst_sqlite.join(file)).expect("target database");
        let backup = rusqlite::backup::Backup::new(&src, &mut dst).expect("init backup");
        backup
            .run_to_completion(100, std::time::Duration::ZERO, None)
            .expect("complete backup");
    }
}

fn write_doc(workspace: &Path, name: &str, blocks: &[(&str, &str)]) {
    let mut text = String::new();
    for (time, body) in blocks {
        write!(text, "- {time}\n{body}\n\n").expect("doc text");
    }
    fs::write(workspace.join(name), text).expect("write doc");
}

fn summaries(session: &WorkspaceSession, trash_only: bool) -> Vec<lomo_application::MemoSummary> {
    let query = MemoQuery {
        search_text: None,
        filters: MemoFilters {
            trash_only,
            ..MemoFilters::default()
        },
        sort: MemoSort::default(),
    };
    let mut items = Vec::new();
    let mut cursor = None;
    let mut visited = BTreeSet::new();
    loop {
        let page = session
            .query_memos_page(
                &query,
                None,
                cursor.as_ref(),
                PageSize::new(256).expect("ps"),
            )
            .expect("summary page");
        items.extend(page.items);
        match page.next_cursor {
            Some(next) => {
                assert!(
                    visited.insert(next.encode().expect("encode page cursor")),
                    "memo cursor loop"
                );
                cursor = Some(next);
            }
            None => break,
        }
    }
    items
}

fn projected_ids(ctx: &Ctx, trash_only: bool) -> BTreeSet<String> {
    summaries(&ctx.session, trash_only)
        .iter()
        .map(|summary| summary.memo_id.clone())
        .collect()
}

fn lift_purge_tombstone(state_dir: &Path, memo_id: &str) {
    let conn = rusqlite::Connection::open(state_dir.join("control.db"))
        .expect("open control.db to lift purge tombstone");
    let removed = conn
        .execute(
            "DELETE FROM purged_memo WHERE memo_id = ?1",
            rusqlite::params![memo_id],
        )
        .expect("delete purge tombstone");
    assert_eq!(removed, 1, "purge tombstone row must exist");
}

fn park_unclassifiable(workspace: &Path) {
    let blob = workspace.join(".lomo/unknown-layout/blob.bin");
    fs::create_dir_all(blob.parent().expect("parent")).expect("blob dir");
    fs::write(&blob, b"opaque").expect("blob");
}

fn write_trash_record(workspace: &Path, record: &TrashRecordV1) {
    let rel = trash_record_relative_path(&record.memo_id, &record.source_path).expect("trash path");
    let abs = workspace.join(rel.as_str());
    fs::create_dir_all(abs.parent().expect("record dir")).expect("record dir");
    write_trash_record_atomic(&abs, record).expect("write record");
}

fn write_purge_tombstone(state_dir: &Path, memo_id: &str, operation_id: &str) {
    lomo_store::ControlStore::open(state_dir)
        .expect("open control store")
        .record_purged_memo(memo_id, 1_757_600_000_000, Some(operation_id))
        .expect("record purge tombstone");
}

fn ghost_record(
    memo_id: &str,
    source_path: &str,
    claimed: &[u8],
    trashed_at_ms: i64,
) -> TrashRecordV1 {
    TrashRecordV1::try_new(TrashRecordCreate {
        memo_id: memo_id.to_owned(),
        source_path: source_path.to_owned(),
        time_part: "10:02:00".to_owned(),
        source_fingerprint: SourceFingerprint::of_bytes(claimed).as_str().to_owned(),
        chronology_epoch_ms: 1_757_400_000_000,
        trashed_at_ms,
        body: "ghost trash body".to_owned(),
        tags: Vec::new(),
        attachments: Vec::new(),
        reminders: Vec::new(),
        has_todo: false,
        has_url: false,
    })
    .expect("record")
}

fn remove_trash_record(workspace: &Path, memo_id: &str) {
    let path = fs::read_dir(workspace.join(".trash"))
        .expect("trash directory")
        .map(|entry| entry.expect("trash entry").path())
        .find(|path| {
            lomo_workspace::trash_record_path_matches_identity(
                &format!(
                    ".trash/{}",
                    path.file_name().expect("name").to_str().expect("utf8")
                ),
                memo_id,
            )
        })
        .expect("matching recovery record");
    fs::remove_file(path).expect("remove record");
}

fn commit_dual_lane(ctx: &Ctx, victim: &str) {
    write_trash_record(
        &ctx.workspace,
        &ghost_record(victim, "2026_09_10.md", b"doc", 1_757_500_000_000),
    );
    ctx.session
        .rebuild_projection()
        .expect("a claim matching the live document commits dual lane");
    assert!(
        projected_ids(ctx, true).contains(victim),
        "fixture sanity: the victim is committed trashed"
    );
    assert_equivalent_to_fresh_scan(ctx);
}

fn memo_by_body(ctx: &Ctx, needle: &str) -> String {
    summaries(&ctx.session, false)
        .into_iter()
        .find(|summary| {
            ctx.session
                .projected_memo(&summary.memo_id)
                .expect("snapshot")
                .is_some_and(|snapshot| snapshot.body.contains(needle))
        })
        .expect("matching memo")
        .memo_id
}
