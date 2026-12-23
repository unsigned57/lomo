#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing fixture facts"
)]
mod tests {
    use std::{
        fmt::Write as _,
        fs,
        path::{Path, PathBuf},
        sync::Arc,
    };

    use lomo_application::{
        CreateMemoRequest, DeleteMemoRequest, MemoFilters, MemoQuery, MemoSort, PinMemoRequest,
        PinPolicy, TrashMemoRequest, UpdateMemoRequest, WorkspaceSession, WorkspaceSessionConfig,
    };
    use lomo_core::{CapabilityToken, OperationId, PageSize};
    use lomo_platform_fs::FsPlatformActionExecutor;
    use lomo_store::ControlStore;
    use lomo_workspace::{MemoId, WorkspaceGenerationId, WorkspaceRootId};
    use tempfile::tempdir;

    struct Ctx {
        session: WorkspaceSession,
        workspace: PathBuf,
        state_dir: PathBuf,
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

    fn try_open_with_control(
        workspace: &Path,
        src_state: Option<&Path>,
    ) -> Result<Ctx, lomo_core::LomoError> {
        let dirs = (0..6)
            .map(|_| tempdir().expect("fixture dir"))
            .collect::<Vec<_>>();
        let workspace_path = workspace.to_path_buf();
        let state_dir = fixture_dir(&dirs, 1).to_path_buf();
        if let Some(src) = src_state {
            copy_control_db(src, &state_dir);
        }
        let real = Arc::new(FsPlatformActionExecutor::new(fixture_dir(&dirs, 4))?);
        let capability = CapabilityToken::parse("notes")?;
        real.bind_root(capability.clone(), &workspace_path)?;
        // Android routes retired records through the external capability, while
        // frozen write recovery and the layout head use private storage.
        let records = Arc::new(FsPlatformActionExecutor::new(fixture_dir(&dirs, 4))?);
        records.bind_root(capability.clone(), &state_dir)?;
        let executor = Arc::new(lomo_application::WorkspaceStorageExecutor::new(
            real, records,
        ));
        let session = WorkspaceSession::open(
            WorkspaceSessionConfig {
                capability,
                root_id: WorkspaceRootId::Notes,
                workspace_generation: WorkspaceGenerationId::mint()?,
                time_zone: "UTC".to_owned(),
                date_format: lomo_application::calendar::DateFormat::default(),
                state_dir: state_dir.clone(),
                cache_dir: fixture_dir(&dirs, 2).to_path_buf(),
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
            _dirs: dirs,
        })
    }

    fn open_session(workspace: &Path) -> Ctx {
        try_open_with_control(workspace, None).expect("open session")
    }

    fn summaries(session: &WorkspaceSession) -> Vec<lomo_application::MemoSummary> {
        let query = MemoQuery {
            search_text: None,
            filters: MemoFilters::default(),
            sort: MemoSort::default(),
        };
        session
            .query_memos_page(&query, None, None, PageSize::new(256).expect("ps"))
            .expect("query")
            .items
    }

    fn dump_memos(session: &WorkspaceSession) -> String {
        let mut out = String::new();
        for s in summaries(session) {
            let body = session
                .projected_memo(&s.memo_id)
                .expect("snapshot")
                .map_or_else(String::new, |m| m.body);
            writeln!(
                out,
                "{}|{}|{}|p{}|r{}|{body}",
                s.memo_id,
                s.source_path,
                s.time_part,
                u8::from(s.is_pinned),
                s.content_revision
            )
            .expect("write");
        }
        out
    }

    #[test]
    fn reordered_unique_blocks_keep_control_identities_across_incremental_and_cold_scans() {
        let scratch = tempdir().expect("workspace");
        let ctx = open_session(scratch.path());
        let first = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-1").expect("op"),
                relative_path: Some(
                    lomo_core::RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
                ),
                time_token: Some("09:00:00".to_owned()),
                content: "alpha unique block".to_owned(),
                expected_document_fingerprint: None,
                pinned: true,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 1");
        ctx.session.settle_workspace().expect("settle 1");
        let second = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-2").expect("op"),
                relative_path: Some(
                    lomo_core::RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
                ),
                time_token: Some("10:00:00".to_owned()),
                content: "beta unique block".to_owned(),
                expected_document_fingerprint: Some(first.commit_result.file_fingerprint),
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 2");
        ctx.session.settle_workspace().expect("settle 2");

        // Reorder existing blocks externally using exact spans and append a third block.
        let doc_path = ctx.workspace.join("2026_09_10.md");
        let source =
            lomo_workspace::SourceBytes::try_from_bytes(fs::read(&doc_path).expect("read"))
                .expect("source");
        let document =
            lomo_workspace::parse_workspace_document(&source, "2026_09_10").expect("parse");
        let mut rewritten = document
            .memos()
            .iter()
            .rev()
            .map(|memo| source.slice(memo.memo_span()).expect("slice"))
            .collect::<String>();
        rewritten.push_str("- 11:00:00\ngamma appended\n");
        fs::write(&doc_path, rewritten).expect("external reorder");
        ctx.session.rebuild_projection().expect("rebuild");

        let alpha = ctx
            .session
            .get_memo(&first.memo_id)
            .expect("get")
            .expect("alpha");
        let beta = ctx
            .session
            .get_memo(&second.memo_id)
            .expect("get")
            .expect("beta");
        assert!(alpha.summary.is_pinned);
        assert_eq!(alpha.body, "alpha unique block");
        assert_eq!(beta.body, "beta unique block");

        let cold = try_open_with_control(&ctx.workspace, Some(&ctx.state_dir)).expect("cold");
        assert_eq!(dump_memos(&ctx.session), dump_memos(&cold.session));
    }

    #[test]
    fn ambiguous_external_duplicates_record_conflicts_identically_incremental_and_cold() {
        let scratch = tempdir().expect("workspace");
        let ctx = open_session(scratch.path());
        let first = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("dup-1").expect("op"),
                relative_path: Some(
                    lomo_core::RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
                ),
                time_token: Some("09:00:00".to_owned()),
                content: "shared text".to_owned(),
                expected_document_fingerprint: None,
                pinned: true,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 1");
        ctx.session.settle_workspace().expect("settle 1");
        let _second = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("dup-2").expect("op"),
                relative_path: Some(
                    lomo_core::RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
                ),
                time_token: Some("09:00:00".to_owned()),
                content: "shared text".to_owned(),
                expected_document_fingerprint: Some(first.commit_result.file_fingerprint),
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create 2");
        ctx.session.settle_workspace().expect("settle 2");

        // External rewrite triggers identity conflict/ambiguity tracking.
        fs::write(
            ctx.workspace.join("2026_09_10.md"),
            "<!-- external -->\n- 09:00:00\nshared text\n- 09:00:00\nshared text\n",
        )
        .expect("external ambiguity");

        ctx.session
            .rebuild_projection()
            .expect("admit ambiguous edits");
        let current = dump_memos(&ctx.session);
        assert_eq!(summaries(&ctx.session).len(), 2);
        let cold = try_open_with_control(&ctx.workspace, Some(&ctx.state_dir)).expect("reopen");
        assert_eq!(current, dump_memos(&cold.session));
        let control = ControlStore::open(&ctx.state_dir).expect("open control");
        let map = control
            .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_09_10.md")
            .expect("query map")
            .expect("identity map");
        assert_eq!(map.conflicts(), []);
        assert_eq!(map.unbound(), []);
        assert_eq!(map.archived_conflicts().len(), 2);
        assert!(summaries(&ctx.session).iter().all(|row| !row.is_pinned));
        let pins = control.list_pin_states().expect("preserved pins");
        assert!(
            pins.get(first.memo_id.as_str())
                .is_some_and(Option::is_some)
        );
        let prior = control
            .get_latest_history(first.memo_id.as_str())
            .expect("history")
            .expect("old revision");
        assert_eq!(prior.content, "shared text");
        for conflict in map.archived_conflicts() {
            assert!(map.retired_ids().contains(conflict.previous().memo_id()));
        }
    }

    #[test]
    fn cold_open_recovers_a_persisted_conflict_even_when_markdown_has_not_changed_again() {
        let scratch = tempdir().expect("workspace");
        let path = "2026_09_10.md";
        let file = scratch.path().join(path);
        fs::write(&file, "- 09:00:00\noriginal\n").expect("seed");
        let ctx = open_session(scratch.path());
        let mut ctrl = ControlStore::open(&ctx.state_dir).expect("open control");
        let old = ctrl
            .get_identity_map_for_path(WorkspaceRootId::Notes, path)
            .expect("read")
            .expect("map");
        let text = "- 09:00:00\nreplacement\n";
        fs::write(&file, text).expect("external edit");
        let bytes = lomo_workspace::SourceBytes::try_from_str(text).expect("source");
        let doc = lomo_workspace::parse_workspace_document(&bytes, "2026_09_10").expect("parse");
        let pending = old
            .reconcile_external(OperationId::parse("previous-scan").expect("op"), &doc)
            .expect("pending conflict");
        assert_eq!(pending.conflicts().len(), 1);
        ctrl.upsert_identity_map(&pending, 1)
            .expect("persist old failed scan");
        drop(ctrl);
        let recovered =
            try_open_with_control(scratch.path(), Some(&ctx.state_dir)).expect("recover");
        let visible = summaries(&recovered.session);
        assert_eq!(visible.len(), 1);
        assert_ne!(
            visible.first().expect("current").memo_id,
            old.bindings().first().expect("old").memo_id().as_str()
        );
        let reopened =
            try_open_with_control(scratch.path(), Some(&recovered.state_dir)).expect("stable");
        assert_eq!(
            dump_memos(&recovered.session),
            dump_memos(&reopened.session)
        );
        let memo = visible.first().expect("recovered memo");
        let id = MemoId::parse(&memo.memo_id).expect("memo id");
        reopened
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("after-detach").expect("op"),
                version: lomo_application::MemoVersion::try_from(memo).expect("version"),
                content: "editable after recovery".to_owned(),
                pending_promotes: Vec::new(),
            })
            .expect("edit recovered document");
        reopened.session.settle_workspace().expect("commit edit");
        assert_eq!(
            reopened
                .session
                .get_memo(&id)
                .expect("lookup")
                .expect("edited")
                .body,
            "editable after recovery"
        );
    }

    #[test]
    fn first_open_imports_workspace_identity_once_and_preserves_the_source() {
        let scratch = tempdir().expect("workspace");
        let path = "2026_09_10.md";
        fs::write(scratch.path().join(path), "- 09:00:00\noriginal\n").expect("seed");
        let original = open_session(scratch.path());
        let ctrl = ControlStore::open(&original.state_dir).expect("open control");
        let map = ctrl
            .get_identity_map_for_path(WorkspaceRootId::Notes, path)
            .expect("read")
            .expect("map");
        let record =
            lomo_workspace::memo_identity_record_path(map.root_id(), map.path()).expect("path");
        let legacy = scratch.path().join(record.as_str());
        fs::create_dir_all(legacy.parent().expect("directory")).expect("legacy dir");
        let bytes = map.encode().expect("encode");
        fs::write(&legacy, &bytes).expect("legacy record");
        let imported = open_session(scratch.path());
        assert_eq!(dump_memos(&original.session), dump_memos(&imported.session));
        assert_eq!(fs::read(&legacy).expect("legacy source"), bytes);
        fs::write(&legacy, b"stale invalid record").expect("replace");
        let reopened = try_open_with_control(scratch.path(), Some(&imported.state_dir))
            .expect("no second import");
        assert_eq!(dump_memos(&imported.session), dump_memos(&reopened.session));
    }

    #[test]
    fn corrupt_identity_payload_in_control_db_fails_closed_on_both_arms() {
        let scratch = tempdir().expect("workspace");
        let ctx = open_session(scratch.path());
        ctx.session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("corrupt-seed").expect("op"),
                relative_path: Some(
                    lomo_core::RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
                ),
                time_token: Some("09:00:00".to_owned()),
                content: "seeded".to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("seed");
        ctx.session.settle_workspace().expect("settle");

        let conn =
            rusqlite::Connection::open(ctx.state_dir.join("control.db")).expect("control db");
        conn.execute(
            "UPDATE memo_identity_doc SET map_zstd = X'deadbeef' WHERE source_path = '2026_09_10.md'",
            [],
        )
        .expect("corrupt identity payload");
        drop(conn);

        // Touch document so incremental rebuild reconciles it, and test cold open too.
        fs::write(
            ctx.workspace.join("2026_09_10.md"),
            "- 09:00:00\nseeded\n\n- 09:01:00\nadded\n",
        )
        .expect("touch");
        let inc_err = ctx
            .session
            .rebuild_projection()
            .expect_err("corrupt control identity must fail closed incrementally");
        let Err(cold_err) = try_open_with_control(&ctx.workspace, Some(&ctx.state_dir)) else {
            panic!("corrupt control identity must fail closed on cold open")
        };
        assert_eq!(inc_err.code(), cold_err.code());
    }

    #[test]
    fn lifecycle_operations_write_to_control_db_and_leave_workspace_lomo_clean() {
        let scratch = tempdir().expect("workspace");
        let ctx = open_session(scratch.path());
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("life-create").expect("op"),
                relative_path: Some(
                    lomo_core::RelativeWorkspacePath::parse("2026_09_10.md").expect("path"),
                ),
                time_token: Some("09:00:00".to_owned()),
                content: "initial".to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session.settle_workspace().expect("settle create");

        let updated = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("life-update").expect("op"),
                version: lomo_application::MemoVersion::try_from(&created.commit_result)
                    .expect("version"),
                content: "revised".to_owned(),
                pending_promotes: Vec::new(),
            })
            .expect("update");
        ctx.session.settle_workspace().expect("settle update");

        ctx.session
            .pin_memo(
                PinMemoRequest::new(
                    OperationId::parse("life-pin").expect("op"),
                    created.memo_id.clone(),
                    PinPolicy::Pinned {
                        at_ms: Some(1_757_500_000_000),
                    },
                )
                .expect("pin req"),
            )
            .expect("pin");
        ctx.session.settle_workspace().expect("settle pin");

        ctx.session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("life-del").expect("op"),
                version: lomo_application::MemoVersion::try_from(&updated.commit_result)
                    .expect("version"),
                trashed_at_ms: Some(1_757_500_100_000),
            })
            .expect("delete");
        ctx.session.settle_workspace().expect("settle delete");

        ctx.session
            .apply_trash_action(&TrashMemoRequest {
                operation_id: OperationId::parse("life-purge").expect("op"),
                version: lomo_application::MemoVersion::try_from(
                    &ctx.session
                        .projected_memo(created.memo_id.as_str())
                        .expect("read trash")
                        .expect("trashed memo")
                        .summary,
                )
                .expect("version"),
                action: lomo_application::TrashAction::PermanentDelete,
            })
            .expect("purge");
        ctx.session.settle_workspace().expect("settle purge");

        for legacy in [
            ".lomo/identity",
            ".lomo/state",
            ".lomo/history",
            ".lomo/purged",
        ] {
            assert!(
                !ctx.workspace.join(legacy).exists(),
                "legacy workspace dir {legacy} must not be created"
            );
        }
        assert!(
            ControlStore::open(&ctx.state_dir)
                .expect("control")
                .is_purged(created.memo_id.as_str())
                .expect("is_purged")
        );
    }
}
