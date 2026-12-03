//! Behavior Contract
//! TDD proof: Regression preservation - `cargo test -p lomo-application --test workspace_interchange_contract --test session_transaction_contract --locked`
//! passed before this refactor (`reports/manual/remaining-gates/application-before.log`);
//! the same command is recorded in `application-green.log`.
//! Test Change Justification:
//! Reason category: remove redundant convergence calls from the interchange scenario.
//! Old behavior/assertion being replaced: identical consecutive settle calls performed the same completed barrier twice.
//! Why old assertion is no longer correct: no result assertion changes; one successful settle already certifies durable convergence.
//! Coverage preserved by: all copied memo identities, pins, task bytes and query assertions remain intact.
//! Why this is not fitting the test to the implementation: the contract needs durable bytes before copy, not repeated barrier invocation.
//! Capability: Markdown + `.lomo` is a complete interchange unit between two private sessions.
//! Scenarios:
//! - Given session A creates a task memo and pins it;
//!   When the workspace is copied into a fresh private directory for session B;
//!   Then session B reconstructs the same opaque `MemoId`, pin, and unchecked task.
//! - Given session B toggles the task;
//!   When the updated workspace is copied into session C;
//!   Then Markdown contains `- [x]` and the `MemoId` is unchanged.
//!
//! Observable outcomes: identical `MemoId`, pin flag, Markdown checkbox bytes, reconstructed tasks.
//! TDD proof: TC-01/TC-06 interchange is a first-round acceptance lock, not a UI test.
//! Excludes: Android SAF, network sync, LAN.

#[cfg(test)]
#[expect(
    clippy::expect_used,
    clippy::indexing_slicing,
    reason = "contract tests fail closed on missing interchange facts"
)]
mod tests {
    use std::{fs, path::Path, sync::Arc};

    use lomo_application::{
        CreateMemoRequest, PinMemoRequest, PinPolicy, ToggleTaskRequest, WorkspaceSession,
        WorkspaceSessionConfig,
    };
    use lomo_core::{CapabilityToken, OperationId, RelativeWorkspacePath};
    use lomo_platform_fs::FsPlatformActionExecutor;
    use lomo_store::{MemoFilters, MemoQuery};
    use lomo_workspace::WorkspaceRootId;
    use tempfile::tempdir;

    struct SessionCtx {
        session: WorkspaceSession,
        workspace_path: std::path::PathBuf,
        _workspace: tempfile::TempDir,
        state: tempfile::TempDir,
        _cache: tempfile::TempDir,
        _runtime: tempfile::TempDir,
        _exchange: tempfile::TempDir,
    }

    fn open_on(workspace: tempfile::TempDir) -> SessionCtx {
        let state = tempdir().expect("state");
        let cache = tempdir().expect("cache");
        let runtime = tempdir().expect("runtime");
        let exchange = tempdir().expect("exchange");
        let executor = Arc::new(FsPlatformActionExecutor::new(exchange.path()).expect("exec"));
        let capability = CapabilityToken::parse("notes").expect("cap");
        executor
            .bind_root(capability.clone(), workspace.path())
            .expect("bind");
        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state.path().to_path_buf(),
            cache_dir: cache.path().to_path_buf(),
            runtime_dir: runtime.path().to_path_buf(),
            exchange_dir: exchange.path().to_path_buf(),
            media_stage_root: state.path().join("media-stage"),
        };
        let session = WorkspaceSession::open(config, executor).expect("open");
        SessionCtx {
            workspace_path: workspace.path().to_path_buf(),
            session,
            _workspace: workspace,
            state,
            _cache: cache,
            _runtime: runtime,
            _exchange: exchange,
        }
    }

    fn open_with_control_from(workspace: tempfile::TempDir, src_state: &Path) -> SessionCtx {
        let state = tempdir().expect("state");
        fs::copy(
            src_state.join("control.db"),
            state.path().join("control.db"),
        )
        .expect("copy control.db");
        let cache = tempdir().expect("cache");
        let runtime = tempdir().expect("runtime");
        let exchange = tempdir().expect("exchange");
        let executor = Arc::new(FsPlatformActionExecutor::new(exchange.path()).expect("exec"));
        let capability = CapabilityToken::parse("notes").expect("cap");
        executor
            .bind_root(capability.clone(), workspace.path())
            .expect("bind");
        let config = WorkspaceSessionConfig {
            capability,
            root_id: WorkspaceRootId::Notes,
            workspace_generation: lomo_workspace::WorkspaceGenerationId::mint()
                .expect("workspace generation"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            state_dir: state.path().to_path_buf(),
            cache_dir: cache.path().to_path_buf(),
            runtime_dir: runtime.path().to_path_buf(),
            exchange_dir: exchange.path().to_path_buf(),
            media_stage_root: state.path().join("media-stage"),
        };
        let session = WorkspaceSession::open(config, executor).expect("open");
        SessionCtx {
            workspace_path: workspace.path().to_path_buf(),
            session,
            _workspace: workspace,
            state,
            _cache: cache,
            _runtime: runtime,
            _exchange: exchange,
        }
    }

    fn copy_tree(src: &Path, dst: &Path) {
        fs::create_dir_all(dst).expect("dst");
        for entry in fs::read_dir(src).expect("read") {
            let entry = entry.expect("entry");
            let from = entry.path();
            let to = dst.join(entry.file_name());
            if from.is_dir() {
                copy_tree(&from, &to);
            } else {
                fs::copy(&from, &to).expect("copy file");
            }
        }
    }

    fn copy_workspace(src: &Path) -> tempfile::TempDir {
        let dst = tempdir().expect("copied workspace");
        copy_tree(src, dst.path());
        dst
    }

    fn op(raw: &str) -> OperationId {
        OperationId::parse(raw).expect("op")
    }

    fn assert_rebuilt_memo(
        path: &Path,
        src_state: &Path,
        memo_id: &lomo_workspace::MemoId,
        expected_body: &str,
    ) -> SessionCtx {
        let ctx = open_with_control_from(copy_workspace(path), src_state);
        ctx.session.rebuild_projection().expect("rebuild copy");
        let viewed = ctx
            .session
            .get_memo(memo_id)
            .expect("get")
            .expect("present after copy");
        assert_eq!(viewed.memo_id, memo_id.as_str());
        assert!(viewed.is_pinned);
        assert!(viewed.body.contains(expected_body));
        ctx
    }

    #[test]
    fn copied_workspace_keeps_memo_id_pin_and_toggled_task() {
        let ctx_a = open_on(tempdir().expect("workspace a"));
        let created = ctx_a
            .session
            .create_memo(CreateMemoRequest {
                operation_id: op("create-task"),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_11.md").expect("path")),
                time_token: Some("10:00:00".to_owned()),
                content: "- [ ] buy milk".to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx_a
            .session
            .settle_workspace()
            .expect("committed writes converge");
        let memo_id = created.memo_id;
        assert!(
            memo_id.as_str().starts_with("m_"),
            "session create must mint CSPRNG MemoId, got {}",
            memo_id.as_str()
        );
        ctx_a
            .session
            .pin_memo(
                PinMemoRequest::new(
                    op("pin"),
                    memo_id.clone(),
                    PinPolicy::Pinned {
                        at_ms: Some(1_757_548_800_000),
                    },
                )
                .expect("valid pin command"),
            )
            .expect("pin");
        ctx_a
            .session
            .settle_workspace()
            .expect("committed writes converge");

        let ctx_b = {
            let workspace_a = ctx_a.workspace_path.clone();
            let state_a = ctx_a.state;
            drop(ctx_a.session);
            assert_rebuilt_memo(&workspace_a, state_a.path(), &memo_id, "- [ ] buy milk")
        };
        ctx_b
            .session
            .toggle_task(ToggleTaskRequest {
                operation_id: op("toggle"),
                memo_id: memo_id.clone(),
                line_index: 0,
                done: true,
            })
            .expect("toggle");
        ctx_b
            .session
            .settle_workspace()
            .expect("committed writes converge");
        let markdown_b =
            fs::read_to_string(ctx_b.workspace_path.join("2026_09_11.md")).expect("md b");
        assert!(
            markdown_b.contains("- [x] buy milk"),
            "toggle must write checkbox bytes, got {markdown_b}"
        );

        let ctx_c = {
            let workspace_b = ctx_b.workspace_path.clone();
            let state_b = ctx_b.state;
            drop(ctx_b.session);
            assert_rebuilt_memo(&workspace_b, state_b.path(), &memo_id, "- [x] buy milk")
        };
        let tasks = ctx_c.session.list_tasks().expect("tasks");
        assert!(
            tasks
                .iter()
                .any(|task| task.text == "buy milk" && task.done)
        );
        let pinned = ctx_c
            .session
            .list_memos(&MemoQuery {
                search_text: None,
                filters: MemoFilters {
                    pinned_only: true,
                    ..MemoFilters::default()
                },
                sort: lomo_store::MemoSort::default(),
            })
            .expect("pinned");
        assert_eq!(pinned.items.len(), 1);
        assert_eq!(pinned.items[0].memo_id, memo_id.as_str());
    }
}
