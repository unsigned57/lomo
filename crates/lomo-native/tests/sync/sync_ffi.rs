#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use crate::direct::{DirectSession, attach_posix_session, open_direct_engine};
    use crate::local_git::LocalGit;
    use crate::result_failure::ResultFailureTestExt;
    use crate::result_success::ResultTestExt;
    use lomo_native::{
        SyncBackendConfigDto, SyncConflictPathStatusDto, SyncConflictResolutionDto,
        SyncConflictSessionStateDto, looks_like_lease_id, sync_cycle_status,
        sync_issue_secret_lease, sync_list_conflicts, sync_probe_backend, sync_probe_secret_lease,
        sync_read_conflict_artifact, sync_request_cancel, sync_reset_control_tree,
        sync_resolve_conflicts, sync_revoke_secret_lease, sync_workspace_generation,
    };
    use lomo_store::run_rebuild;
    use lomo_sync::{
        ConflictResolution, ConflictSession, ContentDigest, SessionKind, SyncIdentityFence,
        SyncPath, SyncPaths, SyncSession, conflict_path_from_open, resolve_sync_conflicts,
        write_conflict_artifact, write_conflict_session, write_session,
    };
    use lomo_workspace::{RemoteDatasetId, RemoteIdentityDigest, WorkspaceGenerationId};
    use tempfile::tempdir;

    fn dig(seed: u8) -> ContentDigest {
        ContentDigest::parse(&format!("{seed:02x}").repeat(32)).test_ok("digest")
    }

    fn config_dto(kind: &str, dataset: &str) -> SyncBackendConfigDto {
        SyncBackendConfigDto {
            backend_kind: kind.to_owned(),
            remote_dataset_id: dataset.to_owned(),
            ..SyncBackendConfigDto::default()
        }
    }

    fn path(raw: &str) -> SyncPath {
        SyncPath::parse(raw).test_ok("path")
    }

    fn fence() -> SyncIdentityFence {
        SyncIdentityFence::from_parts(
            &WorkspaceGenerationId::parse(&"ab".repeat(32)).test_ok("gen"),
            &RemoteDatasetId::parse("ds").test_ok("ds"),
            &RemoteIdentityDigest::parse(&"cd".repeat(32)).test_ok("id"),
        )
    }

    fn seed_markdown_conflict(workspace: &std::path::Path) -> SyncPaths {
        let paths = SyncPaths::for_control_root(workspace);
        let mut record = conflict_path_from_open(
            &path("memo/a.md"),
            Some(&dig(1)),
            Some(&dig(2)),
            Some(&dig(0)),
            Some("tok-secret-value-must-not-leak"),
        )
        .test_ok("record");
        let session_id = "ffi-session-1";
        record.local_artifact_ref = Some(
            write_conflict_artifact(&paths, session_id, "local", "memo/a.md", b"# local body\n")
                .test_ok("local art"),
        );
        record.remote_artifact_ref = Some(
            write_conflict_artifact(
                &paths,
                session_id,
                "remote",
                "memo/a.md",
                b"# remote body\n",
            )
            .test_ok("remote art"),
        );
        record.baseline_artifact_ref = Some(
            write_conflict_artifact(
                &paths,
                session_id,
                "baseline",
                "memo/a.md",
                b"# base body\n",
            )
            .test_ok("base art"),
        );
        let session = ConflictSession::open(fence(), session_id, vec![record]).test_ok("open");
        write_conflict_session(&paths, &session).test_ok("write");
        paths
    }

    #[test]
    fn list_conflicts_round_trip_hides_remote_token_value() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        seed_markdown_conflict(&workspace);

        let page = sync_list_conflicts(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
            0,
            10,
        )
        .test_ok("list");
        assert_eq!(page.session, SyncConflictSessionStateDto::Present);
        assert_eq!(page.session_id, "ffi-session-1");
        assert_eq!(page.conflict_revision, 1);
        assert_eq!(page.items.len(), 1);
        let item = page.items.first().expect("item");
        assert_eq!(item.path, "memo/a.md");
        assert_eq!(item.kind, "markdown");
        assert_eq!(item.status, SyncConflictPathStatusDto::Open);
        assert!(item.remote_token_present);
        assert!(item.local_artifact_ref.is_some());
        assert!(item.remote_artifact_ref.is_some());
        assert!(item.baseline_artifact_ref.is_some());
        // Wire must not carry the token value — only presence.
        let encoded = format!("{item:?}");
        assert!(
            !encoded.contains("tok-secret-value-must-not-leak"),
            "remote token value must not appear on FFI wire: {encoded}"
        );
    }

    #[test]
    fn missing_conflict_session_lists_as_absent_not_engine_error() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");

        let page = sync_list_conflicts(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
            0,
            10,
        )
        .test_ok("absent is a domain state");
        assert_eq!(page.session, SyncConflictSessionStateDto::Absent);
        assert!(page.items.is_empty());
        assert_eq!(page.session_id, "");
        assert_eq!(page.conflict_revision, 0);
    }

    #[test]
    fn truncated_conflict_session_lists_as_structured_corrupt_error() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        let paths = SyncPaths::for_control_root(&workspace);
        paths.ensure_layout().expect("layout");
        std::fs::write(&paths.conflicts, b"BAD!").expect("seed");

        let err = sync_list_conflicts(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
            0,
            10,
        )
        .test_err("truncated is EngineError");
        assert_eq!(err.category(), "corruption");
        assert_ne!(err.code(), "conflict_session_missing");
    }

    #[test]
    fn resolve_conflicts_advances_revision_via_ffi() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        seed_markdown_conflict(&workspace);
        let root = workspace.to_string_lossy().into_owned();

        let result = sync_resolve_conflicts(
            root.clone(),
            root.clone(),
            1,
            vec![SyncConflictResolutionDto {
                path: "memo/a.md".to_owned(),
                kind: "keep_local".to_owned(),
                merged_body: None,
            }],
        )
        .test_ok("resolve");
        assert_eq!(result.conflict_revision, 2);
        assert_eq!(result.applied_paths, vec!["memo/a.md".to_owned()]);
        assert_eq!(result.session_id, "ffi-session-1");

        let page = sync_list_conflicts(root.clone(), root, 0, 10).test_ok("list after");
        assert_eq!(page.conflict_revision, 2);
        assert_eq!(
            page.items.first().expect("i").status,
            SyncConflictPathStatusDto::ResolvedKeepLocal
        );
    }

    #[test]
    fn resolve_stale_revision_is_conflict_category() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        let paths = seed_markdown_conflict(&workspace);
        // Advance once via owner API so revision is 2.
        resolve_sync_conflicts(
            &paths,
            1,
            &[ConflictResolution::SkipForNow {
                path: "memo/a.md".to_owned(),
            }],
        )
        .test_ok("owner resolve");

        let err = sync_resolve_conflicts(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
            1,
            vec![SyncConflictResolutionDto {
                path: "memo/a.md".to_owned(),
                kind: "keep_local".to_owned(),
                merged_body: None,
            }],
        )
        .test_err("stale");
        assert_eq!(err.code(), "conflict_revision_stale");
        assert_eq!(err.category(), "conflict");
    }

    #[test]
    fn invalid_resolution_kind_and_empty_workspace_fail_closed() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        seed_markdown_conflict(&workspace);

        let err = sync_resolve_conflicts(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
            1,
            vec![SyncConflictResolutionDto {
                path: "memo/a.md".to_owned(),
                kind: "force_overwrite".to_owned(),
                merged_body: None,
            }],
        )
        .test_err("bad kind");
        assert_eq!(err.code(), "sync_ffi_resolution_kind_invalid");

        let err = sync_list_conflicts(String::new(), String::new(), 0, 10).test_err("empty root");
        assert_eq!(err.code(), "sync_ffi_workspace_root_invalid");
    }

    #[test]
    fn oversize_conflict_page_limit_and_secret_fail_closed() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        seed_markdown_conflict(&workspace);
        let root = workspace.to_string_lossy().into_owned();

        let err = sync_list_conflicts(root.clone(), root, 0, 0).test_err("zero limit");
        assert_eq!(err.code(), "sync_ffi_conflict_page_limit");
        assert_eq!(err.category(), "resource_limit");

        let err = sync_list_conflicts(
            temporary.path().join("ws").to_string_lossy().into_owned(),
            temporary.path().join("ws").to_string_lossy().into_owned(),
            0,
            101,
        )
        .test_err("over page");
        assert_eq!(err.code(), "sync_ffi_conflict_page_limit");

        let huge = vec![0u8; 64 * 1024 + 1];
        let err = sync_issue_secret_lease(huge, 5_000).test_err("secret oversize");
        assert_eq!(err.code(), "sync_ffi_secret_too_large");
        assert_eq!(err.category(), "resource_limit");
    }

    #[test]
    fn secret_lease_round_trip_never_returns_plaintext_as_lease_id() {
        let secret = b"super-secret-token-value-do-not-log".to_vec();
        let lease = sync_issue_secret_lease(secret.clone(), 60_000).test_ok("issue");
        assert!(looks_like_lease_id(&lease.lease_id));
        assert!(!lease.lease_id.contains("super-secret"));
        assert_ne!(lease.lease_id.as_bytes(), secret.as_slice());

        let len = sync_probe_secret_lease(lease.lease_id.clone()).test_ok("probe");
        assert_eq!(len, u32::try_from(secret.len()).expect("len"));

        sync_revoke_secret_lease(lease.lease_id.clone()).test_ok("revoke");
        let err = sync_probe_secret_lease(lease.lease_id).test_err("missing after revoke");
        assert_eq!(err.code(), "secret_lease_missing");
    }

    #[test]
    fn process_death_style_unknown_lease_is_missing_not_plaintext_recovery() {
        // Process death drops the vault; recovery is re-issue credentials, not journal restore.
        let err = sync_probe_secret_lease("lease-999999".to_owned()).test_err("never issued");
        assert!(
            err.code() == "secret_lease_missing" || err.code() == "invalid_secret_lease_id",
            "unexpected code {}",
            err.code()
        );
    }

    #[test]
    fn read_conflict_artifact_returns_seeded_markdown_body() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        seed_markdown_conflict(&workspace);
        let root = workspace.to_string_lossy().into_owned();
        let page = sync_list_conflicts(root.clone(), root.clone(), 0, 10).test_ok("list");
        let item = page.items.first().expect("item");
        let local_ref = item.local_artifact_ref.clone().expect("local ref");
        let body = sync_read_conflict_artifact(root.clone(), root, local_ref).test_ok("read");
        assert_eq!(body, b"# local body\n");
    }

    #[test]
    fn read_conflict_artifact_rejects_traversal_and_empty_ref() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws");
        std::fs::create_dir_all(&workspace).expect("ws");
        seed_markdown_conflict(&workspace);
        let root = workspace.to_string_lossy().into_owned();

        let err = sync_read_conflict_artifact(root.clone(), root.clone(), String::new())
            .test_err("empty");
        assert_eq!(err.code(), "sync_ffi_artifact_ref_invalid");

        let err = sync_read_conflict_artifact(root.clone(), root, "../escape".to_owned())
            .test_err("traversal");
        assert_eq!(err.code(), "invalid_conflict_artifact_ref");
    }

    fn mounted_workspace() -> DirectSession {
        let session = open_direct_engine();
        std::fs::write(
            session.workspace.join("2024_02_02.md"),
            "- 10:00:00\nlocal note\n",
        )
        .expect("seed journal");
        attach_posix_session(&session);
        session
    }

    #[test]
    fn sync_cannot_plan_or_apply_without_an_open_session() {
        let remote = LocalGit::new("ds-composed");
        let session = open_direct_engine();
        for apply in [false, true] {
            let error = session
                .engine
                .sync_run_cycle(
                    session.workspace.display().to_string(),
                    remote.config.clone(),
                    String::new(),
                    apply,
                )
                .test_err("unmounted sync");
            assert_eq!(error.code(), "workspace_session_unavailable");
        }
    }

    #[test]
    fn run_cycle_fail_closed_blank_workspace_and_invalid_backend() {
        let remote = LocalGit::new("ds");
        let session = mounted_workspace();
        let err = session
            .engine
            .sync_run_cycle(String::new(), remote.config, String::new(), false)
            .test_err("blank workspace");
        assert_eq!(err.code(), "sync_ffi_workspace_root_invalid");

        let err = session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                config_dto("not-a-backend", "ds"),
                String::new(),
                false,
            )
            .test_err("invalid backend");
        assert_eq!(err.code(), "sync_ffi_backend_kind_invalid");

        let err = session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                config_dto("git", "ds"),
                String::new(),
                false,
            )
            .test_err("git incomplete");
        assert_eq!(err.code(), "git_config_incomplete");

        // Git remote URL with embedded userinfo is rejected at the FFI edge (before adapter).
        let err = session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                SyncBackendConfigDto {
                    endpoint_url: "https://alice:s3cr3t@example.com/repo.git".to_owned(),
                    git_branch: "main".to_owned(),
                    ..config_dto("git", "ds")
                },
                String::new(),
                false,
            )
            .test_err("git userinfo");
        assert_eq!(err.code(), "git_url_userinfo_rejected");

        // Fields belonging to another backend kind are a wire violation, not a silent borrow.
        let err = session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                SyncBackendConfigDto {
                    s3_bucket: "leaked".to_owned(),
                    ..config_dto("git", "ds")
                },
                String::new(),
                false,
            )
            .test_err("mixed shape");
        assert_eq!(err.code(), "sync_ffi_config_field_mismatch");
    }

    #[test]
    fn a_git_plan_does_not_publish_and_apply_writes_the_original_workspace_bytes() {
        let session = mounted_workspace();
        let remote = LocalGit::new("ds-git-compose");
        let cycle = |apply| {
            session
                .engine
                .sync_run_cycle(
                    session.workspace.display().to_string(),
                    remote.config.clone(),
                    String::new(),
                    apply,
                )
                .test_ok("Git cycle")
        };
        let summary = cycle(false);
        assert!(summary.ensure_present_count >= 1);
        assert_eq!(summary.session_kind, "first_takeover");
        assert!(remote.repository.head().is_err());
        cycle(true);
        assert_eq!(
            remote.file("2024_02_02.md"),
            std::fs::read(session.workspace.join("2024_02_02.md")).expect("local note")
        );
    }

    #[test]
    fn no_test_adapter_can_be_selected_at_the_native_boundary() {
        let session = mounted_workspace();
        for kind in ["fake", "hermetic", "hermetic_fake"] {
            let error = session
                .engine
                .sync_run_cycle(
                    session.workspace.display().to_string(),
                    config_dto(kind, "ds"),
                    String::new(),
                    false,
                )
                .test_err("test adapter must not exist");
            assert_eq!(error.code(), "sync_ffi_backend_kind_invalid");
        }
    }

    #[test]
    fn run_cycle_webdav_missing_secret_lease_fail_closed() {
        let session = mounted_workspace();
        let err = session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                SyncBackendConfigDto {
                    endpoint_url: "https://dav.example/remote.php/dav".to_owned(),
                    identity: "alice".to_owned(),
                    ..config_dto("webdav", "ds-webdav")
                },
                String::new(),
                true,
            )
            .test_err("missing secret");
        assert_eq!(err.code(), "webdav_secret_required");
    }

    #[test]
    fn run_cycle_held_lock_is_busy_without_entering_cycle() {
        let remote = LocalGit::new("ds-lock");
        let session = mounted_workspace();
        let root = session.workspace.display().to_string();
        let state = session
            .engine
            .sync_private_state_root(root.clone())
            .test_ok("private root");
        let paths = SyncPaths::for_control_root(std::path::Path::new(&state));
        let _held = lomo_platform_fs::ProcessFileLock::try_acquire(&paths.cycle_lock)
            .test_ok("hold cycle lock");

        let err = session
            .engine
            .sync_run_cycle(root, remote.config, String::new(), false)
            .test_err("lock held");
        assert_eq!(err.code(), "sync_cycle_lock_held");
        assert_eq!(err.category(), "busy");
        assert!(
            !paths.session.exists(),
            "lock refusal must not write a durable session"
        );
    }

    #[test]
    fn reset_control_tree_removes_sync_records_not_user_markdown() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws-reset");
        std::fs::create_dir_all(&workspace).expect("ws");
        let memo = workspace.join("memos");
        std::fs::create_dir_all(&memo).expect("memos");
        std::fs::write(memo.join("keep.md"), "user-bytes").expect("user markdown");
        let paths = SyncPaths::for_control_root(&workspace);
        write_session(
            &paths,
            &SyncSession::new(fence(), SessionKind::Incremental, "reset-session")
                .test_ok("session"),
        )
        .test_ok("write session");
        assert!(paths.session.exists());

        sync_reset_control_tree(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
        )
        .test_ok("reset");

        assert!(!paths.session.exists());
        assert_eq!(
            std::fs::read(memo.join("keep.md")).expect("user survives"),
            b"user-bytes"
        );
    }

    #[test]
    fn workspace_generation_loads_without_minting() {
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws-gen");
        std::fs::create_dir_all(&workspace).expect("ws");
        let missing = sync_workspace_generation(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
        )
        .test_err("missing generation");
        assert_eq!(missing.code(), "workspace_generation_missing");
        assert!(
            !lomo_workspace::WorkspaceLayout::for_workspace(&workspace)
                .expect("workspace layout")
                .generation_record
                .exists(),
            "read FFI must not mint generation.rec"
        );

        let minted =
            lomo_workspace::load_or_mint_workspace_generation(&workspace).test_ok("mint write");
        let loaded = sync_workspace_generation(
            workspace.to_string_lossy().into_owned(),
            workspace.to_string_lossy().into_owned(),
        )
        .test_ok("load generation");
        assert_eq!(loaded, minted.as_str());
    }

    #[test]
    fn cycle_status_reads_durable_record_and_survives_result_writes() {
        let remote = LocalGit::new("ds-status");
        let session = mounted_workspace();
        let root = session.workspace.display().to_string();
        let state = session
            .engine
            .sync_private_state_root(root.clone())
            .test_ok("private root");

        // No durable cycle yet: honest idle, not a fabricated zero-count record.
        let idle = sync_cycle_status(root.clone(), state.clone()).test_ok("empty status");
        assert!(!idle.has_record);
        assert_eq!(idle.phase, "idle");
        assert_eq!(idle.cycle_seq, 0);

        let summary = session
            .engine
            .sync_run_cycle(root.clone(), remote.config, String::new(), false)
            .test_ok("run composed hermetic");
        assert!(summary.ensure_present_count >= 1);

        // Durable record is the authority: cycle facts round-trip without Kotlin-side state.
        let status = sync_cycle_status(root.clone(), state.clone()).test_ok("status after cycle");
        assert!(status.has_record);
        assert_eq!(status.phase, "completed");
        assert_eq!(status.stage, "finished");
        assert_eq!(status.cycle_seq, 1);
        assert_eq!(status.cycle_id, "cycle-000001");
        assert_eq!(status.backend_kind, "git");
        assert_eq!(status.ensure_present_count, summary.ensure_present_count);
        assert!(status.state_stamp >= 2, "begin+finish bumps the stamp");
        // Plan-only cycle must not claim a successful sync timestamp.
        assert_eq!(status.last_successful_at_ms, None);
        assert!(status.finished_at_ms.is_some());

        // Second read observes the same durable fact — no memory-only state.
        let again = sync_cycle_status(root, state).test_ok("status re-read");
        assert_eq!(again.cycle_id, status.cycle_id);
        assert_eq!(again.state_stamp, status.state_stamp);
    }

    #[test]
    fn request_cancel_rejects_when_no_cycle_running() {
        let remote = LocalGit::new("ds-cancel");
        let session = mounted_workspace();
        let root = session.workspace.display().to_string();
        let state = session
            .engine
            .sync_private_state_root(root.clone())
            .test_ok("private root");

        let err = sync_request_cancel(root.clone(), state.clone()).test_err("no running cycle");
        assert_eq!(err.code(), "sync_cycle_not_running");

        // A completed cycle is not running — cancel must not rewrite a terminal record.
        session
            .engine
            .sync_run_cycle(root.clone(), remote.config, String::new(), false)
            .test_ok("completed cycle");
        let err = sync_request_cancel(root.clone(), state.clone()).test_err("terminal cycle");
        assert_eq!(err.code(), "sync_cycle_not_running");
        let status = sync_cycle_status(root, state).test_ok("status preserved");
        assert_eq!(status.phase, "completed");
        assert!(!status.cancel_requested);
    }

    #[test]
    fn probe_backend_runs_real_adapter_round_trip() {
        let remote = LocalGit::new("ds-probe");
        let temporary = tempdir().expect("temp");
        let workspace = temporary.path().join("ws-probe");
        std::fs::create_dir_all(&workspace).expect("ws");
        lomo_workspace::load_or_mint_workspace_generation(&workspace)
            .expect("workspace generation");
        run_rebuild(&workspace, 8).expect("index seed");
        let root = workspace.to_string_lossy().into_owned();

        let probe = sync_probe_backend(
            root.clone(),
            root.clone(),
            remote.config.clone(),
            String::new(),
        )
        .test_ok("hermetic probe");
        assert_eq!(probe.backend_kind, "git");
        assert_eq!(probe.listed_entry_count, 0);
        assert!(probe.conditional_write);
        assert!(probe.conditional_delete);
        assert!(probe.probed_at_ms > 0);
        // Probe must not invent a cycle record — status stays idle.
        let status = sync_cycle_status(root.clone(), root.clone()).test_ok("post-probe status");
        assert!(!status.has_record);

        let err = sync_probe_backend(
            String::new(),
            String::new(),
            remote.config.clone(),
            String::new(),
        )
        .test_err("blank workspace");
        assert_eq!(err.code(), "sync_ffi_workspace_root_invalid");

        // A held cycle lock refuses the probe — remote mutation observation must not race.
        let paths = SyncPaths::for_control_root(&workspace);
        let _held = lomo_platform_fs::ProcessFileLock::try_acquire(&paths.cycle_lock)
            .test_ok("hold cycle lock");
        let err = sync_probe_backend(root.clone(), root, remote.config, String::new())
            .test_err("probe under held lock");
        assert_eq!(err.code(), "sync_cycle_lock_held");
    }
}
