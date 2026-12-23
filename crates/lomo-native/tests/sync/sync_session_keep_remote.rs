#[cfg(test)]
mod tests {
    use crate::direct::{DirectSession, attach_posix_session, open_direct_engine};
    use crate::local_git::LocalGit;
    use crate::option_success::OptionTestExt;
    use crate::result_failure::ResultFailureTestExt;
    use crate::result_success::ResultTestExt;
    use lomo_native::{SessionCreateMemoRequest, SyncBackendConfigDto};
    use lomo_sync::{
        ConflictPathStatus, ContentDigest, SyncPath, SyncPaths, conflict_path_from_open,
        read_session, write_conflict_artifact, write_conflict_session,
    };
    use std::{fs, path::Path};

    fn seed_keep_remote_on_created_memo(
        session: &DirectSession,
        config: &SyncBackendConfigDto,
        local_body: &str,
        remote_body: &str,
    ) -> (String, String) {
        let commit = session
            .engine
            .session_create_memo(
                SessionCreateMemoRequest {
                    operation_id: "op-keep-remote-create".to_owned(),
                    relative_path: None,
                    time_token: Some("10:15:00".to_owned()),
                    content: local_body.to_owned(),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: Vec::new(),
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                },
                crate::create_observer::returned_commit_only(),
            )
            .test_ok("create memo");
        session
            .engine
            .session_settle_workspace()
            .test_ok("committed writes converge");
        let view = session
            .engine
            .get_memo(commit.memo_id.clone())
            .test_ok("get created")
            .test_ok("created present");
        let source_path = view.summary.source_path;
        let local_bytes = fs::read(session.workspace.join(&source_path)).test_ok("read local file");
        let local_markdown = String::from_utf8(local_bytes.clone()).test_ok("local utf8");
        assert!(
            local_markdown.contains(local_body),
            "created document must contain the local body: {local_markdown}"
        );
        let remote_markdown = local_markdown.replace(local_body, remote_body);
        assert_ne!(
            remote_markdown, local_markdown,
            "remote candidate must differ from local document"
        );
        let local_digest = ContentDigest::from_bytes(&local_bytes);
        let remote_digest = ContentDigest::from_bytes(remote_markdown.as_bytes());
        session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                config.clone(),
                String::new(),
                false,
            )
            .test_ok("establish the current workspace and Git identity");
        let state_root = session
            .engine
            .sync_private_state_root(session.workspace.display().to_string())
            .test_ok("private sync root");
        let mut paths = SyncPaths::for_control_root(Path::new(&state_root));
        paths.workspace_root = session.workspace.clone();
        let mut record = conflict_path_from_open(
            &SyncPath::parse(&source_path).test_ok("sync path"),
            Some(&local_digest),
            Some(&remote_digest),
            None,
            Some("tok-keep-remote"),
        )
        .test_ok("conflict record");
        let session_id = "keep-remote-session";
        record.local_artifact_ref = Some(
            write_conflict_artifact(&paths, session_id, "local", &source_path, &local_bytes)
                .test_ok("local artifact"),
        );
        record.remote_artifact_ref = Some(
            write_conflict_artifact(
                &paths,
                session_id,
                "remote",
                &source_path,
                remote_markdown.as_bytes(),
            )
            .test_ok("remote artifact"),
        );
        record.status = ConflictPathStatus::ResolvedKeepRemote;
        let conflict = lomo_sync::ConflictSession::open(
            read_session(&paths).test_ok("planned session").fence,
            session_id,
            vec![record],
        )
        .test_ok("open conflict session");
        write_conflict_session(&paths, &conflict).test_ok("write conflict session");
        (commit.memo_id, source_path)
    }

    #[test]
    fn sync_cycle_reads_the_open_session_projection_instead_of_an_empty_workspace_cache() {
        let remote = LocalGit::new("ds-keep-remote");
        let session = open_direct_engine();
        attach_posix_session(&session);
        session
            .engine
            .session_create_memo(
                SessionCreateMemoRequest {
                    operation_id: "op-sync-projection".to_owned(),
                    relative_path: None,
                    time_token: Some("10:15:00".to_owned()),
                    content: "real local document".to_owned(),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: Vec::new(),
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                },
                crate::create_observer::returned_commit_only(),
            )
            .test_ok("create");
        let result = session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                remote.config,
                String::new(),
                false,
            )
            .test_ok("plan from session");
        assert_eq!(result.local_entry_count, 1);
        assert_eq!(result.ensure_present_count, 1);
    }

    #[test]
    fn a_pending_keep_remote_pull_cannot_be_applied_to_another_workspace() {
        let remote = LocalGit::new("ds-keep-remote");
        let session = open_direct_engine();
        attach_posix_session(&session);
        let (memo_id, _path) = seed_keep_remote_on_created_memo(
            &session,
            &remote.config,
            "local-keep-remote",
            "remote-keep-remote",
        );

        let error = session
            .engine
            .sync_run_cycle(
                session.exchange.display().to_string(),
                remote.config,
                String::new(),
                true,
            )
            .test_err("different workspace");
        assert_eq!(error.code(), "sync_cycle_workspace_mismatch");

        let after = session
            .engine
            .get_memo(memo_id)
            .test_ok("get after refused cycle")
            .test_ok("memo still present");
        assert_eq!(
            after.body, "local-keep-remote",
            "refused cycle must not rewrite the session memo"
        );
    }

    #[test]
    fn engine_apply_cycle_writes_keep_remote_body_through_workspace_session() {
        let remote = LocalGit::new("ds-keep-remote");
        let session = open_direct_engine();
        attach_posix_session(&session);
        let (memo_id, source_path) = seed_keep_remote_on_created_memo(
            &session,
            &remote.config,
            "local-keep-remote",
            "remote-keep-remote",
        );

        session
            .engine
            .sync_run_cycle(
                session.workspace.display().to_string(),
                remote.config,
                String::new(),
                true,
            )
            .test_ok("engine apply cycle");

        let after = session
            .engine
            .get_memo(memo_id)
            .test_ok("get after engine apply")
            .test_ok("memo still present");
        assert_eq!(
            after.body, "remote-keep-remote",
            "KeepRemote must replace the session memo body via WorkspaceSession"
        );
        session
            .engine
            .session_settle_workspace()
            .test_ok("committed writes converge");
        let markdown =
            fs::read_to_string(session.workspace.join(source_path)).test_ok("read dated");
        assert!(
            markdown.contains("remote-keep-remote"),
            "dated document must contain the remote body: {markdown}"
        );
        assert!(
            !markdown.contains("local-keep-remote"),
            "dated document must drop the displaced local body: {markdown}"
        );
    }
}
