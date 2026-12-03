//! Behavior Contract:
//! Capability: durable `control.db` state overrides cached projection pins and cascades purges
//! identically across incremental reconcile and cold materialize; owner: lomo-application; priority: P0.
//!
//! Scenarios:
//! - Given a cached projection carrying a stale pin while `control.db` records an explicit unpin,
//!   when materializing from the stale cache and forcing a full scan, then the unpinned verdict wins.
//! - Given a cached projection carrying a pin while the memo is purged in `control.db`, when
//!   reconciling or materializing cold, then neither memo nor pin rows survive.
//! - Given a cached pin whose owning source document vanished externally, when materializing over
//!   that cache, then no orphaned `memo_pin` row lands.
//! - Given single or batch permanent delete of a pinned memo, then `memo_pin` cascades cleanly and
//!   matches cold materialize.
//! - Given an untouched pinned survivor alongside another memo's edit, incremental reconcile preserves
//!   the survivor's exact pin row and matches cold materialize.

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing fixture facts"
)]
mod tests {
    use std::{
        collections::BTreeSet,
        fmt::Write as _,
        fs,
        path::{Path, PathBuf},
        sync::Arc,
    };

    use lomo_application::{
        DeleteMemoRequest, MemoFilters, MemoQuery, MemoSort, PermanentDeleteManyRequest,
        PermanentDeleteManyTarget, PinMemoRequest, PinPolicy, WorkspaceSession,
        WorkspaceSessionConfig,
    };
    use lomo_core::{CapabilityToken, OperationId, PageSize, PlatformActionExecutor};
    use lomo_platform_fs::FsPlatformActionExecutor;
    use lomo_workspace::{MemoId, WorkspaceGenerationId, WorkspaceRootId};
    use tempfile::tempdir;

    struct Ctx {
        session: WorkspaceSession,
        workspace: PathBuf,
        state_dir: PathBuf,
        cache_dir: PathBuf,
        _dirs: Vec<tempfile::TempDir>,
    }

    fn fixture_dir(dirs: &[tempfile::TempDir], index: usize) -> &Path {
        dirs.get(index).expect("fixture dir slot").path()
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
            let mut dst =
                rusqlite::Connection::open(dst_sqlite.join(file)).expect("target database");
            let backup = rusqlite::backup::Backup::new(&src, &mut dst).expect("init backup");
            backup
                .run_to_completion(100, std::time::Duration::ZERO, None)
                .expect("complete backup");
        }
    }

    fn open_with(
        workspace: &Path,
        src_state: Option<&Path>,
        src_cache: Option<&Path>,
    ) -> Result<Ctx, lomo_core::LomoError> {
        let dirs = (0..6)
            .map(|_| tempdir().expect("fixture dir"))
            .collect::<Vec<_>>();
        let workspace_path = workspace.to_path_buf();
        let state_dir = fixture_dir(&dirs, 1).to_path_buf();
        let cache_dir = fixture_dir(&dirs, 2).to_path_buf();
        if let Some(src) = src_state {
            copy_control_db(src, &state_dir);
        }
        if let Some(src) = src_cache {
            copy_store_db(src, &cache_dir);
        }
        let real = Arc::new(FsPlatformActionExecutor::new(fixture_dir(&dirs, 4))?);
        let capability = CapabilityToken::parse("notes")?;
        real.bind_root(capability.clone(), &workspace_path)?;
        let executor: Arc<dyn PlatformActionExecutor> = real;
        let session = WorkspaceSession::open(
            WorkspaceSessionConfig {
                capability,
                root_id: WorkspaceRootId::Notes,
                workspace_generation: WorkspaceGenerationId::mint()?,
                time_zone: "UTC".to_owned(),
                date_format: lomo_application::calendar::DateFormat::default(),
                state_dir: state_dir.clone(),
                cache_dir: cache_dir.clone(),
                runtime_dir: fixture_dir(&dirs, 3).to_path_buf(),
                exchange_dir: fixture_dir(&dirs, 4).to_path_buf(),
                media_stage_root: fixture_dir(&dirs, 5).to_path_buf(),
            },
            executor,
        )?;
        Ok(Ctx {
            session,
            workspace: workspace_path,
            state_dir,
            cache_dir,
            _dirs: dirs,
        })
    }

    fn open_session(workspace: &Path) -> Ctx {
        open_with(workspace, None, None).expect("open session")
    }

    fn fresh_oracle(workspace: &Path, src_state: &Path) -> Ctx {
        open_with(workspace, Some(src_state), None).expect("open fresh oracle")
    }

    fn write_doc(workspace: &Path, name: &str, blocks: &[(&str, &str)]) {
        let mut text = String::new();
        for (time, body) in blocks {
            write!(text, "- {time}\n{body}\n\n").expect("doc text");
        }
        fs::write(workspace.join(name), text).expect("write doc");
    }

    fn summaries(
        session: &WorkspaceSession,
        trash_only: bool,
    ) -> Vec<lomo_application::MemoSummary> {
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
                Some(next) => cursor = Some(next),
                None => break,
            }
        }
        items
    }

    fn pin_rows(cache_dir: &Path) -> Vec<(String, i64)> {
        let conn = rusqlite::Connection::open(cache_dir.join(".lomo-sqlite/store.db"))
            .expect("open store db");
        let mut stmt = conn
            .prepare("SELECT memo_id, pinned_at_ms FROM memo_pin ORDER BY memo_id")
            .expect("prepare memo_pin query");
        stmt.query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
            .expect("query memo_pin")
            .collect::<Result<Vec<_>, _>>()
            .expect("collect memo_pin")
    }

    fn public_dump(session: &WorkspaceSession) -> String {
        let mut out = String::new();
        for trash_only in [false, true] {
            for summary in summaries(session, trash_only) {
                let snapshot = session
                    .projected_memo(&summary.memo_id)
                    .expect("snapshot")
                    .expect("projected memo");
                write!(
                    out,
                    "{}|{}|rev{}|p{}|t{}|{:?}|",
                    summary.memo_id,
                    summary.source_path,
                    summary.content_revision,
                    u8::from(summary.is_pinned),
                    u8::from(summary.is_trashed),
                    snapshot.body,
                )
                .expect("dump");
            }
        }
        out
    }

    fn assert_equivalent_to_fresh_scan(ctx: &Ctx) {
        let oracle = fresh_oracle(&ctx.workspace, &ctx.state_dir);
        assert_eq!(public_dump(&ctx.session), public_dump(&oracle.session));
        assert_eq!(pin_rows(&ctx.cache_dir), pin_rows(&oracle.cache_dir));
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

    fn is_pinned(ctx: &Ctx, memo_id: &str) -> bool {
        summaries(&ctx.session, false)
            .iter()
            .any(|summary| summary.memo_id == memo_id && summary.is_pinned)
    }

    fn pin_active(ctx: &Ctx, memo_id: &str, op: &str) {
        ctx.session
            .pin_memo(
                PinMemoRequest::new(
                    OperationId::parse(op).expect("op"),
                    MemoId::parse(memo_id).expect("id"),
                    PinPolicy::Pinned { at_ms: None },
                )
                .expect("pin req"),
            )
            .expect("pin");
        ctx.session.settle_workspace().expect("settle pin");
    }

    fn force_full_scan(workspace: &Path) {
        let dir = workspace.join(".lomo/unknown-layout");
        fs::create_dir_all(&dir).expect("unknown layout dir");
        fs::write(dir.join("force.bin"), b"force-materialize").expect("force scan marker");
    }

    #[test]
    fn attested_unpinned_identity_never_resurrects_a_stale_cached_pin() {
        let scratch = tempdir().expect("workspace");
        write_doc(
            scratch.path(),
            "2026_09_10.md",
            &[("10:00:00", "stayer"), ("10:01:00", "pinned victim")],
        );
        let ctx_a = open_session(scratch.path());
        ctx_a.session.rebuild_projection().expect("seed");
        let victim = memo_by_body(&ctx_a, "pinned victim");
        pin_active(&ctx_a, &victim, "pin-victim");

        let stale_cache = tempdir().expect("stale cache");
        copy_store_db(&ctx_a.cache_dir, stale_cache.path());

        ctx_a
            .session
            .pin_memo(
                PinMemoRequest::new(
                    OperationId::parse("unpin-victim").expect("op"),
                    MemoId::parse(&victim).expect("id"),
                    PinPolicy::Unpinned,
                )
                .expect("unpin req"),
            )
            .expect("unpin");
        ctx_a.session.settle_workspace().expect("settle unpin");
        assert!(!is_pinned(&ctx_a, &victim));

        force_full_scan(&ctx_a.workspace);
        let ctx_b = open_with(
            &ctx_a.workspace,
            Some(&ctx_a.state_dir),
            Some(stale_cache.path()),
        )
        .expect("open with stale cache");
        ctx_b
            .session
            .rebuild_projection()
            .expect("materialize overrides stale pin");

        assert!(!is_pinned(&ctx_b, &victim));
        assert_eq!(pin_rows(&ctx_b.cache_dir), Vec::new());
        assert_equivalent_to_fresh_scan(&ctx_b);
    }

    #[test]
    fn purged_attested_identity_cannot_carry_a_stale_cache_pin() {
        let scratch = tempdir().expect("workspace");
        write_doc(
            scratch.path(),
            "2026_09_10.md",
            &[("10:00:00", "stayer"), ("10:01:00", "pinned victim")],
        );
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed");
        let victim = memo_by_body(&ctx, "pinned victim");
        pin_active(&ctx, &victim, "pin-victim");

        let summary = summaries(&ctx.session, false)
            .into_iter()
            .find(|s| s.memo_id == victim)
            .expect("summary");
        ctx.session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("del-victim").expect("op"),
                memo_id: MemoId::parse(&victim).expect("id"),
                expected_document_fingerprint: summary.file_fingerprint,
                trashed_at_ms: Some(1_757_500_000_000),
            })
            .expect("trash");
        ctx.session.settle_workspace().expect("settle trash");

        let stale_cache = tempdir().expect("stale cache");
        copy_store_db(&ctx.cache_dir, stale_cache.path());

        let trashed = summaries(&ctx.session, true)
            .into_iter()
            .find(|s| s.memo_id == victim)
            .expect("trashed");
        ctx.session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-victim").expect("op"),
                targets: vec![PermanentDeleteManyTarget {
                    memo_id: MemoId::parse(&victim).expect("id"),
                    source_path: trashed.source_path,
                    expected_revision: trashed.content_revision,
                    expected_fingerprint: trashed.file_fingerprint,
                }],
            })
            .expect("purge");
        ctx.session.settle_workspace().expect("settle purge");

        force_full_scan(&ctx.workspace);
        let ctx_b = open_with(
            &ctx.workspace,
            Some(&ctx.state_dir),
            Some(stale_cache.path()),
        )
        .expect("open with stale cache");
        ctx_b
            .session
            .rebuild_projection()
            .expect("materialize drops purged pin");

        assert_eq!(pin_rows(&ctx_b.cache_dir), Vec::new());
        assert_equivalent_to_fresh_scan(&ctx_b);
    }

    #[test]
    fn headless_dead_identity_cache_pin_never_lands_orphaned() {
        let scratch = tempdir().expect("workspace");
        write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "stayer")]);
        write_doc(
            scratch.path(),
            "2026_09_11.md",
            &[("10:01:00", "vanishing pinned")],
        );
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed");
        let victim = memo_by_body(&ctx, "vanishing pinned");
        pin_active(&ctx, &victim, "pin-vanish");

        let stale_cache = tempdir().expect("stale cache");
        copy_store_db(&ctx.cache_dir, stale_cache.path());

        fs::remove_file(ctx.workspace.join("2026_09_11.md")).expect("remove source document");
        force_full_scan(&ctx.workspace);

        let ctx_b = open_with(
            &ctx.workspace,
            Some(&ctx.state_dir),
            Some(stale_cache.path()),
        )
        .expect("open with stale cache");
        ctx_b
            .session
            .rebuild_projection()
            .expect("materialize drops dead pin");

        let live_ids: BTreeSet<_> = summaries(&ctx_b.session, false)
            .into_iter()
            .map(|s| s.memo_id)
            .collect();
        assert!(!live_ids.contains(&victim));
        assert_eq!(pin_rows(&ctx_b.cache_dir), Vec::new());
        assert_equivalent_to_fresh_scan(&ctx_b);
    }

    #[test]
    fn corrupt_control_state_fails_closed_identically_on_live_and_cold_open() {
        let scratch = tempdir().expect("workspace");
        write_doc(scratch.path(), "2026_09_10.md", &[("10:00:00", "pinned")]);
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed");
        let victim = memo_by_body(&ctx, "pinned");
        pin_active(&ctx, &victim, "pin-victim");

        let conn =
            rusqlite::Connection::open(ctx.state_dir.join("control.db")).expect("open control db");
        conn.execute(
            "UPDATE memo_state SET pinned_at_ms = NULL WHERE memo_id = ?1",
            rusqlite::params![victim],
        )
        .expect("corrupt pinned_at_ms");
        drop(conn);

        let incremental_err = ctx
            .session
            .rebuild_projection()
            .expect_err("corrupt pin state must fail closed incrementally");
        let Err(cold_err) = open_with(&ctx.workspace, Some(&ctx.state_dir), None) else {
            panic!("corrupt pin state must fail closed on cold open")
        };
        assert_eq!(incremental_err.code(), cold_err.code());
    }

    #[test]
    fn batch_permanent_delete_and_survivor_pins_match_fresh_materialize() {
        let scratch = tempdir().expect("workspace");
        write_doc(
            scratch.path(),
            "2026_09_10.md",
            &[
                ("10:00:00", "survivor pinned"),
                ("10:01:00", "doomed pinned"),
            ],
        );
        let ctx = open_session(scratch.path());
        ctx.session.rebuild_projection().expect("seed");
        let survivor = memo_by_body(&ctx, "survivor pinned");
        let doomed = memo_by_body(&ctx, "doomed pinned");
        pin_active(&ctx, &survivor, "pin-survivor");
        pin_active(&ctx, &doomed, "pin-doomed");

        let doomed_summary = summaries(&ctx.session, false)
            .into_iter()
            .find(|s| s.memo_id == doomed)
            .expect("doomed summary");
        ctx.session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("trash-doomed").expect("op"),
                memo_id: MemoId::parse(&doomed).expect("id"),
                expected_document_fingerprint: doomed_summary.file_fingerprint,
                trashed_at_ms: Some(1_757_500_000_000),
            })
            .expect("trash doomed");
        ctx.session.settle_workspace().expect("settle trash");

        let trashed = summaries(&ctx.session, true)
            .into_iter()
            .find(|s| s.memo_id == doomed)
            .expect("trashed doomed");
        ctx.session
            .permanently_delete_many(&PermanentDeleteManyRequest {
                operation_id: OperationId::parse("purge-doomed").expect("op"),
                targets: vec![PermanentDeleteManyTarget {
                    memo_id: MemoId::parse(&doomed).expect("id"),
                    source_path: trashed.source_path,
                    expected_revision: trashed.content_revision,
                    expected_fingerprint: trashed.file_fingerprint,
                }],
            })
            .expect("batch purge");
        ctx.session.settle_workspace().expect("settle purge");

        // Unrelated external edit triggers incremental reconcile alongside surviving pin.
        write_doc(scratch.path(), "2026_09_11.md", &[("11:00:00", "neighbor")]);
        ctx.session.rebuild_projection().expect("reconcile");

        let pins = pin_rows(&ctx.cache_dir);
        assert_eq!(pins.len(), 1);
        assert_eq!(
            pins.first().map(|(id, _)| id.as_str()),
            Some(survivor.as_str())
        );
        assert_equivalent_to_fresh_scan(&ctx);
    }
}
