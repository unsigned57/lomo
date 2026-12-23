#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "fixture failures stop the recovery contract"
)]
mod tests {
    use crate::support::TestWorkspace;
    use lomo_application::WorkspaceSession;
    use lomo_core::OperationId;
    use lomo_core::{
        ActionOutcome, ActionResult, LomoError, PlatformAction, PlatformActionBatch,
        PlatformActionExecutor, PlatformBatchResult,
    };
    use lomo_platform_fs::FsPlatformActionExecutor;
    use lomo_workspace::SessionStateLayout;
    use std::{
        collections::BTreeMap,
        fs,
        path::{Path, PathBuf},
        sync::{
            Arc, Mutex,
            atomic::{AtomicUsize, Ordering},
        },
    };

    fn setup_test_context() -> TestWorkspace<ControlledExecutor> {
        TestWorkspace::with_executor("test-notes-root", |inner, workspace| ControlledExecutor {
            inner,
            failure_path: Mutex::new(None),
            fail_after_write: Mutex::new(None),
            foreign_on_read: Mutex::new(None),
            workspace: workspace.to_path_buf(),
            document_writes: AtomicUsize::new(0),
        })
        .expect("open workspace with controlled writes")
    }

    struct ControlledExecutor {
        inner: FsPlatformActionExecutor,
        failure_path: Mutex<Option<String>>,
        fail_after_write: Mutex<Option<String>>,
        foreign_on_read: Mutex<Option<Vec<u8>>>,
        workspace: PathBuf,
        document_writes: AtomicUsize,
    }
    impl PlatformActionExecutor for ControlledExecutor {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            if batch.actions().iter().any(|action|matches!(action,PlatformAction::Read{path,..} if path.as_str()=="2026_11_04.md"))
                && let Some(bytes)=self.foreign_on_read.lock().expect("external write control").take() {
                    fs::write(self.workspace.join("2026_11_04.md"),bytes).map_err(|error|lomo_application::error::storage("fixture_external_write",error.to_string()))?;
            }
            if let Some(PlatformAction::WriteFromExchange { path, .. }) = batch.actions().first()
                && self
                    .failure_path
                    .lock()
                    .expect("failure control")
                    .as_ref()
                    .is_some_and(|needle| path.as_str().contains(needle))
            {
                return Ok(PlatformBatchResult::new(
                    batch.schema_version(),
                    batch.job_id().clone(),
                    batch.batch_id().clone(),
                    batch.attempt(),
                    vec![ActionResult::new(
                        batch.actions().first().expect("action").id().clone(),
                        ActionOutcome::Failed(lomo_application::error::storage(
                            "injected_batch_write",
                            "controlled write failure",
                        )),
                    )],
                ));
            }
            let result = self.inner.execute(batch)?;
            for (action, outcome) in batch.actions().iter().zip(result.action_results()) {
                if matches!(action, PlatformAction::WriteFromExchange { path, .. } if path.as_str()=="2026_11_04.md")
                    && matches!(outcome.outcome(), ActionOutcome::Applied(_))
                {
                    self.document_writes.fetch_add(1, Ordering::SeqCst);
                }
            }
            if let Some(needle) = self.fail_after_write.lock().expect("post-write fault").as_deref()
                && batch.actions().iter().any(|action| {
                    matches!(action, PlatformAction::WriteFromExchange { path, .. } if path.as_str().contains(needle))
                })
            {
                return Ok(PlatformBatchResult::new(
                    batch.schema_version(),
                    batch.job_id().clone(),
                    batch.batch_id().clone(),
                    batch.attempt(),
                    vec![ActionResult::new(
                        batch.actions().first().expect("action").id().clone(),
                        ActionOutcome::Failed(lomo_application::error::storage(
                            "injected_batch_write",
                            "controlled post-write failure",
                        )),
                    )],
                ));
            }
            Ok(result)
        }
    }
    fn snapshot(root: &Path) -> BTreeMap<PathBuf, Vec<u8>> {
        fn visit(root: &Path, path: &Path, out: &mut BTreeMap<PathBuf, Vec<u8>>) {
            if !path.exists() {
                return;
            }
            for entry in fs::read_dir(path).expect("fixture directory") {
                let path = entry.expect("entry").path();
                if path.is_dir() {
                    visit(root, &path, out);
                } else {
                    out.insert(
                        path.strip_prefix(root).expect("relative").to_path_buf(),
                        fs::read(path).expect("file"),
                    );
                }
            }
        }
        let mut out = BTreeMap::new();
        visit(root, root, &mut out);
        out
    }
    fn restore(root: &Path, files: &BTreeMap<PathBuf, Vec<u8>>) {
        for (path, bytes) in files {
            let path = root.join(path);
            fs::create_dir_all(path.parent().expect("parent")).expect("directory");
            fs::write(path, bytes).expect("restore file");
        }
    }
    fn clear(root: &Path) {
        for entry in fs::read_dir(root).expect("fixture directory") {
            let path = entry.expect("entry").path();
            if path.is_dir() {
                fs::remove_dir_all(path).expect("remove fixture tree");
            } else {
                fs::remove_file(path).expect("remove fixture file");
            }
        }
    }
    #[test]
    fn consecutive_edits_recover_as_one_write_after_a_partial_batch_failure() {
        let mut ctx = setup_test_context();
        let created = crate::create(&ctx, "initial-body").expect("seed memo");
        let original = snapshot(&ctx.workspace_path);
        let state = SessionStateLayout::for_state_dir(&ctx.config.state_dir);
        drop(ctx.session);
        let original_state = snapshot(&ctx.config.state_dir);
        ctx.session = WorkspaceSession::open(
            ctx.config.clone(),
            Arc::<ControlledExecutor>::clone(&ctx.executor),
        )
        .expect("reopen baseline session");
        let mut pending = BTreeMap::new();
        let mut payloads = BTreeMap::new();
        let mut version =
            lomo_application::MemoVersion::try_from(&created.commit_result).expect("version");
        let mut attempts = Vec::new();
        for (operation, body) in [
            ("z-first-edit", "first edit"),
            ("a-second-edit", "second edit"),
        ] {
            *ctx.executor.failure_path.lock().expect("fault") = Some("2026_11_04.md".to_owned());
            let request = lomo_application::UpdateMemoRequest {
                operation_id: OperationId::parse(operation).expect("op"),
                version,
                content: body.to_owned(),
                pending_promotes: Vec::new(),
            };
            let result = ctx
                .session
                .update_memo(request.clone())
                .expect("commit edit");
            ctx.session
                .settle_workspace()
                .expect_err("controlled document failure");
            pending.extend(snapshot(&state.intents.join("pending")));
            payloads.extend(snapshot(&state.intent_payloads));
            *ctx.executor.failure_path.lock().expect("fault") = None;
            ctx.session
                .settle_workspace()
                .expect("converge fixture edit");
            version =
                lomo_application::MemoVersion::try_from(&result.commit_result).expect("version");
            attempts.push((request, result));
        }
        drop(ctx.session);
        clear(&ctx.workspace_path);
        restore(&ctx.workspace_path, &original);
        clear(&ctx.config.cache_dir);
        clear(&ctx.config.state_dir);
        restore(&ctx.config.state_dir, &original_state);
        if state.intents.join("pending").exists() {
            clear(&state.intents.join("pending"));
        }
        restore(&state.intents.join("pending"), &pending);
        if state.intent_payloads.exists() {
            clear(&state.intent_payloads);
        }
        restore(&state.intent_payloads, &payloads);
        ctx.executor.document_writes.store(0, Ordering::SeqCst);
        *ctx.executor.fail_after_write.lock().expect("fault") = Some("2026_11_04.md".to_owned());
        let Err(failure) = WorkspaceSession::open(
            ctx.config.clone(),
            Arc::<ControlledExecutor>::clone(&ctx.executor),
        ) else {
            panic!("coalesced apply must be interrupted");
        };
        assert_eq!(failure.code(), "injected_batch_write");
        assert_eq!(ctx.executor.document_writes.load(Ordering::SeqCst), 1);
        assert_eq!(snapshot(&state.intents.join("pending")).len(), 2);
        *ctx.executor.fail_after_write.lock().expect("fault") = None;
        let recovered =
            WorkspaceSession::open(ctx.config, Arc::<ControlledExecutor>::clone(&ctx.executor))
                .expect("resume batch");
        assert_eq!(
            recovered
                .get_memo(&created.memo_id)
                .expect("memo")
                .expect("present")
                .body,
            "second edit"
        );
        assert_eq!(
            recovered
                .list_history(&created.memo_id, None, 10)
                .expect("history")
                .items
                .len(),
            3
        );
        for (request, result) in attempts {
            let replay = recovered.update_memo(request).expect("replay");
            assert!(replay.commit_result.idempotent_replay);
            assert_eq!(
                replay.commit_result.content_revision,
                result.commit_result.content_revision
            );
        }
        assert_eq!(ctx.executor.document_writes.load(Ordering::SeqCst), 1);
        assert!(snapshot(&state.intents.join("pending")).is_empty());
    }
    #[test]
    fn a_live_burst_publishes_each_revision_and_settles_the_last_document_version() {
        let ctx = setup_test_context();
        let created = crate::create(&ctx, "burst-base").expect("seed memo");
        let mut version =
            lomo_application::MemoVersion::try_from(&created.commit_result).expect("version");
        let mut attempts = Vec::new();
        for index in 0..32 {
            let request = lomo_application::UpdateMemoRequest {
                operation_id: OperationId::parse(&format!("live-edit-{index}")).expect("op"),
                version,
                content: format!("live revision {index}"),
                pending_promotes: Vec::new(),
            };
            let result = ctx.session.update_memo(request.clone()).expect("live edit");
            assert_eq!(result.commit_result.content_revision, index + 2);
            assert_eq!(
                ctx.session
                    .get_memo(&created.memo_id)
                    .expect("read committed view")
                    .expect("memo")
                    .body,
                request.content
            );
            version =
                lomo_application::MemoVersion::try_from(&result.commit_result).expect("version");
            attempts.push((request, result));
        }
        ctx.session.settle_workspace().expect("settle burst");
        assert_eq!(
            ctx.session
                .write_convergence()
                .expect("convergence")
                .backlog,
            0
        );
        let bytes = fs::read_to_string(ctx.workspace_path.join("2026_11_04.md")).expect("document");
        assert!(bytes.contains("live revision 31"));
        assert!(!bytes.contains("live revision 30"));
        assert_eq!(
            ctx.session
                .list_history(&created.memo_id, None, 64)
                .expect("history")
                .items
                .len(),
            33
        );
        for (request, result) in attempts {
            let replay = ctx.session.update_memo(request).expect("replay each edit");
            assert!(replay.commit_result.idempotent_replay);
            assert_eq!(
                replay.commit_result.content_revision,
                result.commit_result.content_revision
            );
        }
    }
    #[test]
    fn an_external_change_at_the_next_physical_observation_survives_queued_edits() {
        let ctx = setup_test_context();
        let created = crate::create(&ctx, "external-base").expect("seed memo");
        let first = ctx
            .session
            .update_memo(lomo_application::UpdateMemoRequest {
                operation_id: OperationId::parse("before-foreign").expect("op"),
                version: lomo_application::MemoVersion::try_from(&created.commit_result)
                    .expect("version"),
                content: "first logical edit".to_owned(),
                pending_promotes: Vec::new(),
            })
            .expect("first edit");
        let foreign = b"- 10:00:00\nforeign content must survive\n".to_vec();
        *ctx.executor
            .foreign_on_read
            .lock()
            .expect("external control") = Some(foreign.clone());
        let next = ctx
            .session
            .update_memo(lomo_application::UpdateMemoRequest {
                operation_id: OperationId::parse("after-foreign").expect("op"),
                version: lomo_application::MemoVersion::try_from(&first.commit_result)
                    .expect("version"),
                content: "must not overwrite foreign content".to_owned(),
                pending_promotes: Vec::new(),
            });
        let failure = match next {
            Err(error) => error,
            Ok(_) => ctx
                .session
                .settle_workspace()
                .expect_err("convergence must expose the external conflict"),
        };
        assert!(
            ["stale_document_baseline", "stale_transaction_baseline"].contains(&failure.code())
        );
        assert_eq!(
            fs::read(ctx.workspace_path.join("2026_11_04.md")).expect("preserved source"),
            foreign
        );
    }
}
