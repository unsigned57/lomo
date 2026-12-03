//! Behavior Contract
//! Capability: retain exact identity and operation semantics across real partial writes and scans.
//! Scenarios: completed creates replay without writing; a crash after the Markdown write resumes
//! the frozen identity plan; external reorder preserves exact block identities; ambiguous edits
//! create durable conflict evidence; unspecified create paths use dated journals.
//! Observable outcomes: actual source bytes, stable memo IDs, query bodies and .lomo records.
//! TDD proof: the initial implementation duplicates a partially written create, rewrites completed
//! creates, binds external reorders by position, and defaults to notes.md.
//! Journal budget scenarios: Given completed operations, When a new command commits, Then no
//! completed payload/receipt is read and journal metadata stays below 32 KiB for a 48 KiB memo.
//! Given a real delete followed by executor failure, When the same restore retries, Then its
//! durable operation witness completes the restore without duplicating Markdown.
//! Journal TDD proof: the added `committed_journal/new_commit/restore_after` tests fail against the
//! history scan and delete Boolean implementation; GREEN uses the same filtered contract command.
//! Epoch retirement scenarios: Given a committed operation, When the session closes its epoch,
//! Then a durable witness replaces the deleted receipt and a later retry of the same operation ID
//! fails with `operation_expired` instead of re-executing. Given two closed epochs, When a retry
//! names an operation from either, Then both still expire. Given a reopened epoch, When a new
//! operation ID arrives, Then it is admitted normally.
//! Epoch TDD proof: without the retirement witness the retry falls through to the new-command path
//! and fails with `identity_operation_mismatch`; GREEN returns `operation_expired`.
//! Excludes: UI, network providers, terminal rendering and Android lifecycle.

#[cfg(test)]
mod tests {
    use std::{
        fmt::Debug,
        fs,
        sync::{
            Arc,
            atomic::{AtomicBool, Ordering},
        },
    };

    use lomo_application::{
        CreateMemoRequest, DeleteMemoRequest, PinMemoRequest, PinPolicy, RestoreMemoRequest,
        UpdateMemoRequest, WorkspaceSession, WorkspaceSessionConfig,
    };
    use lomo_core::{
        ActionOutcome, ActionResult, CapabilityToken, ErrorCategory, LomoError, OperationId,
        PlatformAction, PlatformActionBatch, PlatformActionExecutor, PlatformBatchResult,
        RelativeWorkspacePath, RetryDisposition,
    };
    use lomo_platform_fs::FsPlatformActionExecutor;
    use lomo_store::ControlStore;
    use lomo_workspace::WorkspaceRootId;

    trait TestResult<T> {
        fn value(self) -> T;
    }

    impl<T, E: Debug> TestResult<T> for Result<T, E> {
        fn value(self) -> T {
            match self {
                Ok(value) => value,
                Err(error) => panic!("unexpected failure: {error:?}"),
            }
        }
    }

    trait TestOption<T> {
        fn some(self) -> T;
    }

    impl<T> TestOption<T> for Option<T> {
        fn some(self) -> T {
            self.unwrap_or_else(|| panic!("unexpected None in test"))
        }
    }

    struct Fixture {
        temp: tempfile::TempDir,
        config: WorkspaceSessionConfig,
        executor: Arc<FsPlatformActionExecutor>,
    }

    impl Fixture {
        fn new() -> Self {
            let temp = tempfile::tempdir().value();
            fs::create_dir(temp.path().join("notes")).value();
            let capability = CapabilityToken::parse("notes").value();
            let config = WorkspaceSessionConfig {
                capability: capability.clone(),
                root_id: WorkspaceRootId::Notes,
                workspace_generation: lomo_workspace::WorkspaceGenerationId::mint().value(),
                time_zone: "UTC".to_owned(),
                date_format: lomo_application::calendar::DateFormat::default(),
                state_dir: temp.path().join("state"),
                cache_dir: temp.path().join("cache"),
                runtime_dir: temp.path().join("runtime"),
                exchange_dir: temp.path().join("exchange"),
                media_stage_root: temp.path().join("media-stage"),
            };
            let executor = Arc::new(FsPlatformActionExecutor::new(&config.exchange_dir).value());
            executor
                .bind_root(capability, temp.path().join("notes"))
                .value();
            Self {
                temp,
                config,
                executor,
            }
        }

        fn open(&self) -> WorkspaceSession {
            let executor = Arc::clone(&self.executor);
            WorkspaceSession::open(self.config.clone(), executor).value()
        }

        fn request(op: &str, content: &str) -> CreateMemoRequest {
            CreateMemoRequest {
                operation_id: OperationId::parse(op).value(),
                relative_path: Some(RelativeWorkspacePath::parse("2026_09_09.md").value()),
                time_token: Some("09:00:00".to_owned()),
                content: content.to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            }
        }

        fn path(&self) -> std::path::PathBuf {
            self.temp.path().join("notes/2026_09_09.md")
        }
    }

    #[test]
    fn committed_create_replay_returns_the_same_id_without_a_second_write() {
        let fixture = Fixture::new();
        let request = Fixture::request("once", "one memo");
        let session = fixture.open();
        let first = session.create_memo(request.clone()).value();
        session.settle_workspace().value();
        let original = fs::read(fixture.path()).value();
        let replay = session.create_memo(request).value();
        session.settle_workspace().value();
        assert_eq!(replay.memo_id, first.memo_id);
        assert_eq!(
            replay.commit_result.event_sequence,
            first.commit_result.event_sequence
        );
        assert_eq!(fs::read(fixture.path()).value(), original);
    }

    #[test]
    fn command_json_cannot_construct_invalid_body_time_or_edit_baseline() {
        let create = Fixture::request("typed-create", "valid body");
        let valid = serde_json::to_value(&create).value();
        let round_trip: CreateMemoRequest = serde_json::from_value(valid.clone()).value();
        assert_eq!(round_trip, create);
        for (key, invalid) in [
            (
                "content",
                serde_json::json!("x".repeat(lomo_workspace::MAX_EDITABLE_MEMO_UTF8_CHARS + 1)),
            ),
            ("time_token", serde_json::json!("99:99")),
            (
                "expected_document_fingerprint",
                serde_json::json!("not-a-fingerprint"),
            ),
        ] {
            let mut value = valid.clone();
            value
                .as_object_mut()
                .unwrap_or_else(|| panic!("request JSON object"))
                .insert(key.to_owned(), invalid);
            if let Ok(request) = serde_json::from_value::<CreateMemoRequest>(value) {
                panic!("invalid {key} decoded as {request:?}");
            }
        }
    }

    fn journal_files(root: &std::path::Path) -> Vec<std::path::PathBuf> {
        let mut directories = vec![root.to_owned()];
        let mut files = Vec::new();
        while let Some(directory) = directories.pop() {
            for entry in fs::read_dir(directory).value() {
                let path = entry.value().path();
                if path.is_dir() {
                    directories.push(path);
                } else {
                    files.push(path);
                }
            }
        }
        files
    }

    #[test]
    fn committed_journal_metadata_is_independent_of_historical_body_bytes() {
        let fixture = Fixture::new();
        let session = fixture.open();
        session
            .create_memo(Fixture::request("large", &"x".repeat(48 * 1024)))
            .value();
        session.settle_workspace().value();
        let bytes: u64 = journal_files(&fixture.config.state_dir.join("intents"))
            .iter()
            .map(|path| fs::metadata(path).value().len())
            .sum();
        assert!(
            bytes < 32 * 1024,
            "committed metadata retained {bytes} bytes of file payload"
        );
    }

    #[test]
    fn new_commit_does_not_read_an_unrelated_completed_receipt() {
        let fixture = Fixture::new();
        let session = fixture.open();
        session
            .create_memo(Fixture::request("old", "first"))
            .value();
        session.settle_workspace().value();
        let receipt = journal_files(&fixture.config.state_dir.join("intents"))
            .into_iter()
            .find(|path| path.file_name().is_some_and(|name| name == "old.rec"))
            .unwrap_or_else(|| panic!("completed receipt missing"));
        fs::write(&receipt, b"corrupt historical evidence").value();
        let created = session
            .create_memo(Fixture::request("new", "second"))
            .value();
        session.settle_workspace().value();
        assert!(created.commit_result.core_revision > 0);
        assert_eq!(fs::read(receipt).value(), b"corrupt historical evidence");
    }

    struct FailAfterDelete {
        executor: Arc<FsPlatformActionExecutor>,
        failed: AtomicBool,
    }

    impl PlatformActionExecutor for FailAfterDelete {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            let result = self.executor.execute(batch)?;
            if batch
                .actions()
                .iter()
                .any(|action| matches!(action, PlatformAction::Delete { .. }))
                && !self.failed.swap(true, Ordering::SeqCst)
            {
                return Err(lomo_application::error::storage(
                    "injected_after_delete",
                    "the delete reached disk before the host disconnected",
                ));
            }
            Ok(result)
        }
    }

    #[test]
    fn restore_after_a_real_delete_failure_replays_without_duplicate_content() {
        let fixture = Fixture::new();
        let executor = Arc::new(FailAfterDelete {
            executor: Arc::clone(&fixture.executor),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(fixture.config.clone(), executor).value();
        let created = session
            .create_memo(Fixture::request("create", "restored exactly once"))
            .value();
        session.settle_workspace().value();
        session
            .delete_memo(DeleteMemoRequest {
                operation_id: OperationId::parse("delete").value(),
                memo_id: created.memo_id.clone(),
                expected_document_fingerprint: created.commit_result.file_fingerprint,
                trashed_at_ms: None,
            })
            .value();
        session.settle_workspace().value();
        let request = RestoreMemoRequest {
            operation_id: OperationId::parse("restore").value(),
            memo_id: created.memo_id.clone(),
        };
        // The restore commits its intent; the injected delete failure stalls convergence and
        // surfaces from the settle, while the frozen intent stays queued for the retry below.
        session.restore_memo(&request).value();
        let Err(error) = session.settle_workspace() else {
            panic!("injected delete failure must stall convergence visibly");
        };
        assert_eq!(error.code(), "injected_after_delete");
        session.restore_memo(&request).value();
        session.settle_workspace().value();
        assert_eq!(
            fs::read_to_string(fixture.path())
                .value()
                .matches("restored exactly once")
                .count(),
            1
        );
        assert!(session.get_memo(&created.memo_id).value().is_some());
    }

    struct FailIdentityWrite {
        executor: Arc<FsPlatformActionExecutor>,
        failed: AtomicBool,
    }

    impl PlatformActionExecutor for FailIdentityWrite {
        fn execute(&self, batch: &PlatformActionBatch) -> Result<PlatformBatchResult, LomoError> {
            let mut results = Vec::new();
            for action in batch.actions() {
                let is_markdown_write = matches!(
                    action,
                    PlatformAction::WriteFromExchange { path, .. }
                        if std::path::Path::new(path.as_str())
                            .extension()
                            .is_some_and(|ext| ext.eq_ignore_ascii_case("md"))
                );
                let result = self.executor.execute_action(action);
                if matches!(result.outcome(), ActionOutcome::Failed(_)) {
                    results.push(result);
                    break;
                }
                if is_markdown_write && !self.failed.swap(true, Ordering::SeqCst) {
                    let failure = LomoError::from_platform_boundary(
                        ErrorCategory::Storage,
                        "injected_identity_failure",
                        RetryDisposition::Transient,
                        None,
                        None,
                        "the preceding document write really reached the filesystem",
                    )?;
                    results.push(ActionResult::new(
                        action.id().clone(),
                        ActionOutcome::Failed(failure),
                    ));
                    break;
                }
                results.push(result);
            }
            Ok(PlatformBatchResult::new(
                batch.schema_version(),
                batch.job_id().clone(),
                batch.batch_id().clone(),
                batch.attempt(),
                results,
            ))
        }
    }

    #[test]
    fn retry_after_a_real_document_write_completes_the_original_frozen_plan() {
        let fixture = Fixture::new();
        let executor = Arc::new(FailIdentityWrite {
            executor: Arc::clone(&fixture.executor),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(fixture.config.clone(), executor).value();
        let request = Fixture::request("partial", "saved once");
        // The create commits its intent; the identity write fails while converging, after the
        // document bytes really landed, and the frozen plan stays journaled.
        session.create_memo(request.clone()).value();
        let Err(failure) = session.settle_workspace() else {
            panic!("the injected identity write must stall convergence");
        };
        assert_eq!(failure.code(), "injected_identity_failure");
        assert_eq!(
            fs::read_to_string(fixture.path()).value(),
            "- 09:00:00\nsaved once\n"
        );
        drop(session);
        let reopened = fixture.open();
        let committed = reopened.create_memo(request).value();
        reopened.settle_workspace().value();
        let body = fs::read_to_string(fixture.path()).value();
        assert_eq!(body.matches("saved once").count(), 1);
        assert_eq!(
            reopened
                .get_memo(&committed.memo_id)
                .value()
                .map(|memo| memo.body),
            Some("saved once".to_owned())
        );
    }

    #[test]
    fn external_reorder_keeps_exact_block_identity_in_the_rebuilt_projection() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let first = session
            .create_memo(Fixture::request("first", "first body"))
            .value();
        session.settle_workspace().value();
        let second = session
            .create_memo(Fixture::request("second", "second body"))
            .value();
        session.settle_workspace().value();
        let source =
            lomo_workspace::SourceBytes::try_from_bytes(fs::read(fixture.path()).value()).value();
        let document = lomo_workspace::parse_workspace_document(&source, "2026_09_09").value();
        let reversed = document
            .memos()
            .iter()
            .rev()
            .map(|memo| source.slice(memo.memo_span()).value())
            .collect::<String>();
        fs::write(fixture.path(), reversed).value();
        session.rebuild_projection().value();
        assert_eq!(
            session
                .get_memo(&first.memo_id)
                .value()
                .map(|memo| memo.body),
            Some("first body".to_owned())
        );
        assert_eq!(
            session
                .get_memo(&second.memo_id)
                .value()
                .map(|memo| memo.body),
            Some("second body".to_owned())
        );
    }

    #[test]
    fn ambiguous_external_edits_publish_identity_conflicts_instead_of_positional_guesses() {
        let fixture = Fixture::new();
        let session = fixture.open();
        session
            .create_memo(Fixture::request("first", "same"))
            .value();
        session.settle_workspace().value();
        session
            .create_memo(Fixture::request("second", "same"))
            .value();
        session.settle_workspace().value();
        fs::write(
            fixture.path(),
            "<!-- external -->\n- 09:00:00\nsame\n- 09:00:00\nsame\n",
        )
        .value();
        // A rebuild may expose recovery as an error, but must preserve inspectable durable evidence.
        let result = session.rebuild_projection();
        if let Err(error) = result {
            assert_eq!(error.category(), ErrorCategory::Conflict);
        }
        let control = ControlStore::open(&fixture.config.state_dir).value();
        let map = control
            .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_09_09.md")
            .value()
            .unwrap_or_else(|| panic!("missing identity map"));
        assert!(
            !map.conflicts().is_empty(),
            "external ambiguity must be recorded in control.db"
        );
    }

    #[test]
    fn default_create_uses_a_date_filename_and_a_real_clock_time() {
        let fixture = Fixture::new();
        let mut request = Fixture::request("defaults", "dated memo");
        request.relative_path = None;
        request.time_token = None;
        let session = fixture.open();
        let created = session.create_memo(request).value();
        session.settle_workspace().value();
        let memo = session
            .get_memo(&created.memo_id)
            .value()
            .unwrap_or_else(|| panic!("created memo must be projected"));
        let stem = memo
            .source_path
            .rsplit('/')
            .next()
            .and_then(|name| name.strip_suffix(".md"))
            .unwrap_or_else(|| panic!("Markdown extension"));
        let parts: Vec<_> = stem.split('_').map(str::len).collect();
        assert_eq!(parts, vec![4, 2, 2]);
        assert!(!fixture.temp.path().join("notes/notes.md").exists());
    }

    #[test]
    fn empty_creation_cancels_without_writing_workspace_files() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let Err(error) = session.create_memo(Fixture::request("empty", " \t\r\n")) else {
            panic!("empty content is a cancellation");
        };
        assert_eq!(error.category(), ErrorCategory::Cancelled);
        assert_eq!(
            fs::read_dir(fixture.temp.path().join("notes"))
                .value()
                .count(),
            0
        );
    }

    #[test]
    fn memo_commands_cannot_write_metadata_git_control_or_non_markdown_paths() {
        let fixture = Fixture::new();
        let session = fixture.open();
        for target in [".lomo/forbidden.md", ".git/config.md", "notes.txt"] {
            let mut request = Fixture::request("invalid-document", "body");
            request.relative_path = Some(RelativeWorkspacePath::parse(target).value());
            let Err(error) = session.create_memo(request) else {
                panic!("invalid document target was written: {target}");
            };
            assert_eq!(error.code(), "invalid_memo_document_path");
            assert!(!fixture.temp.path().join("notes").join(target).exists());
        }
        assert_eq!(
            fs::read_dir(fixture.temp.path().join("notes"))
                .value()
                .count(),
            0
        );
    }

    #[test]
    fn memo_chronology_uses_the_explicit_workspace_time_zone() {
        let mut fixture = Fixture::new();
        fixture.config.time_zone = "Asia/Shanghai".to_owned();
        let session = fixture.open();
        let created = session
            .create_memo(Fixture::request("zone", "local morning"))
            .value();
        session.settle_workspace().value();
        let memo = session
            .get_memo(&created.memo_id)
            .value()
            .unwrap_or_else(|| panic!("created memo"));
        assert_eq!(memo.created_at_ms, 1_788_915_600_000);
    }

    #[test]
    fn configured_date_format_is_applied_by_the_shared_create_service() {
        let mut fixture = Fixture::new();
        fixture.config.date_format = lomo_application::calendar::DateFormat::MmDdYyyyHyphen;
        let session = fixture.open();
        let mut request = Fixture::request("format", "formatted filename");
        request.relative_path = None;
        let created = session.create_memo(request).value();
        session.settle_workspace().value();
        let memo = session
            .get_memo(&created.memo_id)
            .value()
            .unwrap_or_else(|| panic!("created memo"));
        let stem = memo
            .source_path
            .rsplit('/')
            .next()
            .and_then(|name| name.strip_suffix(".md"))
            .unwrap_or_else(|| panic!("Markdown filename"));
        assert_eq!(
            stem.split('-').map(str::len).collect::<Vec<_>>(),
            vec![2, 2, 4]
        );
    }

    #[test]
    fn opening_a_cold_workspace_indexes_existing_notes_without_client_orchestration() {
        let fixture = Fixture::new();
        fs::write(fixture.path(), "- 09:00:00\nexisting note\n").value();
        let session = fixture.open();
        let page = session
            .list_memos(&lomo_store::MemoQuery {
                search_text: None,
                filters: lomo_store::MemoFilters::default(),
                sort: lomo_store::MemoSort::default(),
            })
            .value();
        assert_eq!(page.items.len(), 1);
        let id = lomo_workspace::MemoId::parse(
            &page.items.first().unwrap_or_else(|| panic!("memo")).memo_id,
        )
        .value();
        update(&session, &id, "edit-import", "edited existing note");
        assert_eq!(
            session.get_memo(&id).value().map(|memo| memo.body),
            Some("edited existing note".to_owned())
        );
    }

    #[test]
    fn cold_cache_recovers_a_partially_written_update_before_publishing_ready() {
        let fixture = Fixture::new();
        let initial = fixture.open();
        let created = initial
            .create_memo(Fixture::request("create", "before edit"))
            .value();
        initial.settle_workspace().value();
        drop(initial);
        let executor = Arc::new(FailIdentityWrite {
            executor: Arc::clone(&fixture.executor),
            failed: AtomicBool::new(false),
        });
        let session = WorkspaceSession::open(fixture.config.clone(), executor).value();
        let before = session
            .get_memo(&created.memo_id)
            .value()
            .unwrap_or_else(|| panic!("memo"));
        let request = UpdateMemoRequest {
            operation_id: OperationId::parse("partial-update").value(),
            memo_id: created.memo_id.clone(),
            content: "after edit".to_owned(),
            expected_document_fingerprint: before.file_fingerprint,
            pending_promotes: Vec::new(),
        };
        session.update_memo(request.clone()).value();
        let Err(error) = session.settle_workspace() else {
            panic!("injected partial update must stall convergence");
        };
        assert_eq!(error.code(), "injected_identity_failure");
        assert_eq!(
            fs::read_to_string(fixture.path()).value(),
            "- 09:00:00\nafter edit\n"
        );
        drop(session);
        fs::remove_dir_all(&fixture.config.cache_dir).value();
        let restored = fixture.open();
        assert_eq!(
            restored
                .get_memo(&created.memo_id)
                .value()
                .map(|memo| memo.body),
            Some("after edit".to_owned())
        );
        let replay = restored.update_memo(request).value();
        assert_eq!(replay.commit_result.content_revision, 2);
        assert!(replay.event_sequence > created.commit_result.event_sequence);
    }

    fn update(
        session: &WorkspaceSession,
        memo: &lomo_workspace::MemoId,
        operation: &str,
        content: &str,
    ) -> lomo_application::UpdateMemoResult {
        let before = session
            .get_memo(memo)
            .value()
            .unwrap_or_else(|| panic!("active memo"));
        let committed = session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse(operation).value(),
                memo_id: memo.clone(),
                content: content.to_owned(),
                expected_document_fingerprint: before.file_fingerprint,
                pending_promotes: Vec::new(),
            })
            .value();
        session.settle_workspace().value();
        committed
    }

    #[test]
    fn history_uses_the_canonical_v2_head_and_immutable_parent_chain() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let first = session
            .create_memo(Fixture::request("create", "version one"))
            .value();
        session.settle_workspace().value();
        let control = ControlStore::open(&fixture.config.state_dir).value();
        let old_head = control
            .get_latest_history(first.memo_id.as_str())
            .value()
            .unwrap_or_else(|| panic!("old head"));
        update(&session, &first.memo_id, "edit", "version two");
        let new_head = control
            .get_latest_history(first.memo_id.as_str())
            .value()
            .unwrap_or_else(|| panic!("new head"));
        assert_eq!(
            new_head.parent_id.as_deref(),
            Some(old_head.revision_id.as_str())
        );
        assert_eq!(new_head.revision_seq, 2);
        assert_eq!(new_head.content, "version two");
        let chain = control
            .list_history_revisions(first.memo_id.as_str())
            .value();
        assert_eq!(chain.len(), 2);
    }

    #[test]
    fn rebuild_restores_revision_before_accepting_the_next_edit() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let created = session
            .create_memo(Fixture::request("create", "one"))
            .value();
        session.settle_workspace().value();
        update(&session, &created.memo_id, "second", "two");
        session.rebuild_projection().value();
        let third = update(&session, &created.memo_id, "third", "three");
        assert_eq!(third.commit_result.content_revision, 3);
    }

    #[test]
    fn merged_history_preserves_both_revisions_at_the_same_generation() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let created = session
            .create_memo(Fixture::request("create", "merged body"))
            .value();
        session.settle_workspace().value();
        let control = ControlStore::open(&fixture.config.state_dir).value();
        let identity_map = control
            .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_09_09.md")
            .value()
            .unwrap_or_else(|| panic!("missing identity map"));
        drop(control);
        drop(session);

        // Build a fresh state directory with legacy `.lomo/{identity,history}` containing a diamond merge DAG.
        let legacy_state = fixture.temp.path().join("legacy-import-state");
        let legacy_cache = fixture.temp.path().join("legacy-import-cache");
        let id_rel =
            lomo_workspace::memo_identity_record_path(identity_map.root_id(), identity_map.path())
                .value();
        let id_file = legacy_state.join(id_rel.as_str());
        fs::create_dir_all(id_file.parent().unwrap_or_else(|| panic!("id parent"))).value();
        fs::write(&id_file, identity_map.encode().value()).value();

        let paths = lomo_workspace::WorkspaceLayout::for_workspace_with_layout(
            &legacy_state,
            lomo_workspace::LomoLayoutVersion::V2,
        );
        let root = lomo_workspace::HistoryRevisionV2::create(
            created.memo_id.as_str(),
            &[],
            "merged body".to_owned(),
            lomo_workspace::SourceFingerprint::of_bytes(b"merged body").as_str(),
            "",
            5_000,
        )
        .value();
        let branch = |content: &str| {
            lomo_workspace::HistoryRevisionV2::create(
                created.memo_id.as_str(),
                std::slice::from_ref(&root),
                content.to_owned(),
                lomo_workspace::SourceFingerprint::of_bytes(content.as_bytes()).as_str(),
                "",
                10_000,
            )
            .value()
        };
        let left = branch("left branch");
        let right = branch("right branch");
        let merged = lomo_workspace::HistoryRevisionV2::create(
            created.memo_id.as_str(),
            &[left.clone(), right.clone()],
            "merged body".to_owned(),
            lomo_workspace::SourceFingerprint::of_bytes(b"merged body").as_str(),
            "",
            20_000,
        )
        .value();
        for revision in [&root, &left, &right, &merged] {
            lomo_workspace::write_history_revision(&paths, revision).value();
        }
        lomo_workspace::write_history_head(
            &paths,
            &lomo_workspace::HistoryHead {
                memo_id: created.memo_id.as_str().to_owned(),
                head_revision_id: merged.revision_id,
            },
        )
        .value();

        let mut legacy_config = fixture.config.clone();
        legacy_config.state_dir = legacy_state;
        legacy_config.cache_dir = legacy_cache.clone();
        let executor: Arc<dyn PlatformActionExecutor> =
            Arc::<FsPlatformActionExecutor>::clone(&fixture.executor);
        let legacy_session = WorkspaceSession::open(legacy_config, executor).value();
        legacy_session.rebuild_projection().value();
        let store = lomo_store::Store::open_projection(&legacy_cache).value();
        let page = store
            .list_memo_history(created.memo_id.as_str(), None, 20)
            .value();
        let bodies: Vec<_> = page
            .items
            .iter()
            .map(|revision| revision.content.as_str())
            .collect();
        assert_eq!(bodies.len(), 4);
        assert!(bodies.contains(&"left branch"));
        assert!(bodies.contains(&"right branch"));
    }

    #[test]
    fn a_workspace_unpin_overrides_another_devices_stale_cached_pin() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let mut request = Fixture::request("create", "shared pin state");
        request.pinned = true;
        let created = session.create_memo(request).value();
        session.settle_workspace().value();
        drop(session);

        // Snapshot `cache_dir` while the projection still holds `is_pinned = true`.
        let stale_cache_dir = fixture.temp.path().join("stale-cache");
        fs::create_dir_all(&stale_cache_dir).value();
        for entry in fs::read_dir(&fixture.config.cache_dir).value() {
            let entry = entry.value();
            if entry.path().is_file() {
                fs::copy(entry.path(), stale_cache_dir.join(entry.file_name())).value();
            }
        }

        // Unpin in `control.db`, leaving the stale projection snapshot behind.
        let active = fixture.open();
        active
            .pin_memo(
                PinMemoRequest::new(
                    OperationId::parse("unpin").value(),
                    created.memo_id.clone(),
                    PinPolicy::Unpinned,
                )
                .value(),
            )
            .value();
        active.settle_workspace().value();
        drop(active);

        // Mounting with the stale projection cache must reconcile from `control.db` unpin authority.
        let mut stale_config = fixture.config.clone();
        stale_config.cache_dir = stale_cache_dir;
        let executor: Arc<dyn PlatformActionExecutor> =
            Arc::<FsPlatformActionExecutor>::clone(&fixture.executor);
        let reopened = WorkspaceSession::open(stale_config, executor).value();
        reopened.rebuild_projection().value();
        assert_eq!(
            reopened
                .get_memo(&created.memo_id)
                .value()
                .map(|memo| memo.is_pinned),
            Some(false)
        );
    }

    #[test]
    fn unknown_layout_version_is_rejected_without_mutating_the_workspace() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let bytes = lomo_workspace::encode_record(&lomo_workspace::LomoPayload {
            kind: lomo_workspace::LomoRecordKind::LayoutHead,
            record_id: "layout".to_owned(),
            body_json: r#"{"layout":"V999"}"#.to_owned(),
        })
        .value();
        fs::create_dir_all(fixture.temp.path().join("notes/.lomo")).value();
        let head = fixture.temp.path().join("notes/.lomo/layout_head.rec");
        fs::write(&head, &bytes).value();
        let Err(error) = session.rebuild_projection() else {
            panic!("unknown newer layout must reject downgrade");
        };
        assert_eq!(error.code(), "unsupported_workspace_layout");
        assert_eq!(fs::read(head).value(), bytes);
    }

    #[test]
    fn stale_edit_evidence_contains_original_current_and_draft_bytes() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let created = session
            .create_memo(Fixture::request("create", "original body"))
            .value();
        session.settle_workspace().value();
        let baseline = fs::read(fixture.path()).value();
        let current = b"- 09:00:00\r\nexternal edit\r\n";
        fs::write(fixture.path(), current).value();
        let Err(error) = session.update_memo(UpdateMemoRequest {
            operation_id: OperationId::parse("conflict").value(),
            memo_id: created.memo_id,
            content: "editor draft".to_owned(),
            expected_document_fingerprint: created.commit_result.file_fingerprint,
            pending_promotes: Vec::new(),
        }) else {
            panic!("stale edit must fail");
        };
        assert_eq!(error.category(), ErrorCategory::Conflict);
        let evidence: serde_json::Value = serde_json::from_slice(
            &fs::read(fixture.config.state_dir.join("drafts/conflict.json")).value(),
        )
        .value();
        session.settle_workspace().value();
        assert_eq!(
            evidence.get("baseline_bytes"),
            Some(&serde_json::json!(baseline))
        );
        assert_eq!(
            evidence.get("current_bytes"),
            Some(&serde_json::json!(current.as_slice()))
        );
        assert_eq!(
            evidence.get("draft_content"),
            Some(&serde_json::json!("editor draft"))
        );
        assert_eq!(fs::read(fixture.path()).value(), current);
    }

    #[test]
    fn sealing_a_session_retires_the_receipt_and_expires_a_retry() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let request = Fixture::request("sealed-op", "only memo");
        session.create_memo(request.clone()).value();
        session.settle_workspace().value();
        let committed = fixture
            .config
            .state_dir
            .join("intents/committed/sealed-op.rec");
        assert!(
            committed.exists(),
            "a committed receipt must exist before seal"
        );
        let before = fs::read(fixture.path()).value();
        assert!(session.seal().value());
        assert!(
            !committed.exists(),
            "the retirement witness replaces the deleted receipt"
        );
        assert!(
            fixture
                .config
                .state_dir
                .join("intents/lifecycle.rec")
                .exists(),
            "the durable epoch witness must outlive the receipt"
        );
        drop(session);

        let reopened = fixture.open();
        assert!(reopened.seal().value());
        let Err(error) = reopened.create_memo(request) else {
            panic!("a retired operation must not be re-executed");
        };
        assert_eq!(error.code(), "operation_expired");
        assert_eq!(
            fs::read(fixture.path()).value(),
            before,
            "an expired retry must not rewrite the workspace"
        );
    }

    #[test]
    fn a_reopened_epoch_accepts_new_operations_after_retirement() {
        let fixture = Fixture::new();
        let session = fixture.open();
        session
            .create_memo(Fixture::request("epoch-one", "first memo"))
            .value();
        session.settle_workspace().value();
        assert!(session.seal().value());
        drop(session);

        let reopened = fixture.open();
        let created = reopened
            .create_memo(Fixture::request("epoch-two", "second memo"))
            .value();
        reopened.settle_workspace().value();
        assert!(created.commit_result.core_revision > 0);
        let body = fs::read_to_string(fixture.path()).value();
        assert!(body.contains("first memo"));
        assert!(body.contains("second memo"));
    }

    #[test]
    fn retirement_witnesses_are_retained_across_the_retry_window() {
        let fixture = Fixture::new();
        let session = fixture.open();
        let first = Fixture::request("epoch-one-op", "first memo");
        session.create_memo(first.clone()).value();
        session.settle_workspace().value();
        assert!(session.seal().value());
        session
            .create_memo(Fixture::request("epoch-two-op", "second memo"))
            .value();
        session.settle_workspace().value();
        assert!(session.seal().value());
        drop(session);

        let reopened = fixture.open();
        for request in [first, Fixture::request("epoch-two-op", "second memo")] {
            let Err(error) = reopened.create_memo(request) else {
                panic!("a witnessed retirement must still expire after a later epoch");
            };
            assert_eq!(error.code(), "operation_expired");
        }
    }

    #[test]
    fn maintenance_checks_the_verified_projection_once_until_due_again() {
        let fixture = Fixture::new();
        let session = fixture.open();
        assert!(session.check_projection_integrity_if_due().value());
        assert!(!session.check_projection_integrity_if_due().value());
    }

    fn remove_control_db(state_dir: &std::path::Path) {
        for suffix in ["", "-wal", "-shm"] {
            let candidate = state_dir.join(format!("control.db{suffix}"));
            if candidate.exists() {
                fs::remove_file(candidate).value();
            }
        }
    }

    fn seed_legacy_history_chain(
        state_dir: &std::path::Path,
        memo_id: &str,
        count: u64,
        first_body: Option<&str>,
    ) -> lomo_workspace::WorkspaceLayout {
        let layout = lomo_workspace::WorkspaceLayout::for_workspace_with_layout(
            state_dir,
            lomo_workspace::LomoLayoutVersion::V2,
        );
        fs::create_dir_all(layout.history.join("heads")).value();
        fs::create_dir_all(layout.history.join("objects")).value();
        let mut chain = Vec::new();
        for generation in 1..=count {
            let body = if generation == 1
                && let Some(initial) = first_body
            {
                initial.to_owned()
            } else {
                format!("legacy rev {generation}")
            };
            let fp = lomo_workspace::SourceFingerprint::of_bytes(body.as_bytes())
                .as_str()
                .to_owned();
            let parents: Vec<lomo_workspace::HistoryRevisionV2> = chain
                .last()
                .cloned()
                .map_or_else(Vec::new, |prev| vec![prev]);
            let rev = lomo_workspace::HistoryRevisionV2::create(
                memo_id,
                &parents,
                body,
                &fp,
                "",
                1_700_000_000_000 + i64::try_from(generation).value(),
            )
            .value();
            lomo_workspace::write_history_revision(&layout, &rev).value();
            chain.push(rev);
        }
        lomo_workspace::write_history_head(
            &layout,
            &lomo_workspace::HistoryHead {
                memo_id: memo_id.to_owned(),
                head_revision_id: chain.last().some().revision_id.clone(),
            },
        )
        .value();
        layout
    }

    struct PendingLegacyEditSeed<'a> {
        state_dir: &'a std::path::Path,
        memo_id: &'a lomo_workspace::MemoId,
        update_op: &'a OperationId,
        before_fp: String,
        after_fp: String,
        before_md: &'a [u8],
        after_md: &'a [u8],
        legacy_id_rel: &'a str,
        old_id_bytes: &'a [u8],
        new_id_bytes: &'a [u8],
    }

    fn write_pending_legacy_edit_record(seed: PendingLegacyEditSeed<'_>) {
        let state_layout = lomo_workspace::SessionStateLayout::for_state_dir(seed.state_dir);
        fs::create_dir_all(&state_layout.intent_payloads).value();
        fs::create_dir_all(state_layout.intents.join("pending")).value();
        let store_payload = |bytes: &[u8]| -> serde_json::Value {
            let digest = lomo_workspace::SourceFingerprint::of_bytes(bytes);
            fs::write(state_layout.intent_payloads.join(digest.as_str()), bytes).value();
            serde_json::json!({
                "digest": digest.as_str(),
                "length": u64::try_from(bytes.len()).value(),
            })
        };
        let body_digest =
            lomo_workspace::SourceFingerprint::of_bytes(b"recovered after legacy crash");
        let rev_id = lomo_workspace::RevisionId::compute(
            seed.memo_id.as_str(),
            &[],
            body_digest.as_str(),
            "",
        );
        let mutations = vec![lomo_store::DocumentPublication {
            mutation: lomo_store::SafProjectionMutation {
                operation_id: seed.update_op.as_str().to_owned(),
                kind: lomo_store::SafProjectionMutationKind::Update,
                memo_id: seed.memo_id.as_str().to_owned(),
                expected_revision: 1,
                expected_fingerprint: Some(seed.before_fp),
                projection: Some(lomo_store::ScannedMemoProjection {
                    memo_id: seed.memo_id.as_str().to_owned(),
                    source_path: "2026_09_09.md".to_owned(),
                    time_part: "09:00:00".to_owned(),
                    file_fingerprint: seed.after_fp,
                    chronology_epoch_ms: 1_700_000_000_000,
                    body: "recovered after legacy crash".to_owned(),
                    tags: Vec::new(),
                    attachment_paths: Vec::new(),
                    has_todo: false,
                    has_url: false,
                    reminders: Vec::new(),
                }),
                trashed_at_ms: None,
                batch_targets: Vec::new(),
            },
            history: Some(lomo_store::ScannedHistoryProjection {
                memo_id: seed.memo_id.as_str().to_owned(),
                record_id: rev_id.as_str().to_owned(),
                revision: 2,
                created_at_ms: 1_700_000_001_000,
                content: "recovered after legacy crash".to_owned(),
                file_fingerprint: body_digest.as_str().to_owned(),
            }),
        }];
        let mutations_bytes = serde_json::to_vec(&mutations).value();
        let pending_body = serde_json::json!({
            "schema": 2_u32,
            "operation_id": seed.update_op.as_str(),
            "memo_id": seed.memo_id.as_str(),
            "path": "2026_09_09.md",
            "payload_digest": lomo_workspace::SourceFingerprint::of_bytes(b"legacy-edit-payload").as_str(),
            "created_at_ms": 1_700_000_001_000_i64,
            "clock_before": { "core_revision": 10_u64, "event_sequence": 10_u64 },
            "mutation_count": 1_u64,
            "started_files": 1_usize,
            "files": [
                {
                    "action": "Write",
                    "path": "2026_09_09.md",
                    "before": store_payload(seed.before_md),
                    "after": store_payload(seed.after_md)
                },
                {
                    "action": "Write",
                    "path": seed.legacy_id_rel,
                    "before": store_payload(seed.old_id_bytes),
                    "after": store_payload(seed.new_id_bytes)
                }
            ],
            "mutations": store_payload(&mutations_bytes)
        });
        lomo_store::write_record_atomic(
            &state_layout
                .intents
                .join("pending")
                .join(format!("{}.rec", seed.update_op.as_str())),
            &lomo_store::LomoPayload {
                kind: lomo_store::LomoRecordKind::Operation,
                record_id: seed.update_op.as_str().to_owned(),
                body_json: pending_body.to_string(),
            },
        )
        .value();
    }

    #[test]
    fn upgrade_recovers_legacy_pending_edit_without_control_identity_before_retiring_lomo() {
        let fixture = Fixture::new();
        fs::create_dir_all(&fixture.config.state_dir).value();
        let records_executor =
            Arc::new(FsPlatformActionExecutor::new(&fixture.config.exchange_dir).value());
        records_executor
            .bind_root(fixture.config.capability.clone(), &fixture.config.state_dir)
            .value();
        let workspace_concrete = Arc::clone(&fixture.executor);
        let workspace_executor: Arc<dyn PlatformActionExecutor> = workspace_concrete;
        let records_dyn: Arc<dyn PlatformActionExecutor> = records_executor;
        let split_executor: Arc<dyn PlatformActionExecutor> = Arc::new(
            lomo_application::WorkspaceStorageExecutor::new(workspace_executor, records_dyn),
        );

        let seed_session =
            WorkspaceSession::open(fixture.config.clone(), Arc::clone(&split_executor)).value();
        let created = seed_session
            .create_memo(Fixture::request("seed-edit", "initial memo body"))
            .value();
        seed_session.settle_workspace().value();
        drop(seed_session);

        let doc_rel = lomo_workspace::WorkspaceRelativePath::parse("2026_09_09.md").value();
        let control = ControlStore::open(&fixture.config.state_dir).value();
        let prev_map = control
            .get_identity_map_for_path(WorkspaceRootId::Notes, doc_rel.as_str())
            .value()
            .some();
        drop(control);

        let before_md = fs::read(fixture.path()).value();
        let before_doc = lomo_workspace::parse_workspace_document(
            &lomo_workspace::SourceBytes::try_from_bytes(before_md.clone()).value(),
            "2026_09_09",
        )
        .value();
        let update_op = OperationId::parse("legacy-pending-edit").value();
        let target_identity = prev_map
            .locator(&created.memo_id)
            .value()
            .resolve(WorkspaceRootId::Notes, &doc_rel, &before_doc)
            .value()
            .identity()
            .clone();
        let cmd = lomo_workspace::DocumentPatchCommand::Replace {
            path: doc_rel.clone(),
            expected_fingerprint: before_doc.source().fingerprint().clone(),
            identity: target_identity,
            content: "recovered after legacy crash".to_owned(),
        };
        let patched = lomo_workspace::plan_document_patch(&before_doc, &cmd).value();
        let patch_outcome = prev_map
            .apply_patch(
                update_op.clone(),
                lomo_workspace::MemoIdentityChange::Update(created.memo_id.clone()),
                &before_doc,
                &patched,
            )
            .value();
        let updated_map = patch_outcome.map;
        let legacy_id_rel =
            lomo_workspace::memo_identity_record_path(WorkspaceRootId::Notes, &doc_rel).value();
        let legacy_id_abs = fixture.config.state_dir.join(legacy_id_rel.as_str());
        fs::create_dir_all(legacy_id_abs.parent().some()).value();
        let old_id_bytes = prev_map.encode().value();
        let new_id_bytes = updated_map.encode().value();
        fs::write(&legacy_id_abs, &old_id_bytes).value();
        remove_control_db(&fixture.config.state_dir);

        fs::write(fixture.path(), patched.result_bytes()).value();
        write_pending_legacy_edit_record(PendingLegacyEditSeed {
            state_dir: &fixture.config.state_dir,
            memo_id: &created.memo_id,
            update_op: &update_op,
            before_fp: before_doc.source().fingerprint().as_str().to_owned(),
            after_fp: patch_outcome
                .document
                .source()
                .fingerprint()
                .as_str()
                .to_owned(),
            before_md: &before_md,
            after_md: patched.result_bytes(),
            legacy_id_rel: legacy_id_rel.as_str(),
            old_id_bytes: &old_id_bytes,
            new_id_bytes: &new_id_bytes,
        });

        let reopened = WorkspaceSession::open(fixture.config.clone(), split_executor).value();
        reopened.settle_legacy_migration().value();
        let view = reopened
            .projected_memo(created.memo_id.as_str())
            .value()
            .some();
        assert_eq!(view.body, "recovered after legacy crash");

        let control_after = ControlStore::open(&fixture.config.state_dir).value();
        assert_eq!(
            control_after
                .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_09_09.md")
                .value()
                .some(),
            updated_map
        );
        assert!(!fixture.config.state_dir.join(".lomo/identity").exists());
    }

    #[test]
    fn upgrade_retries_cleanup_when_control_db_already_committed_and_objects_missing() {
        let fixture = Fixture::new();
        let legacy_lomo = fixture.config.state_dir.join(".lomo");
        let layout = lomo_workspace::WorkspaceLayout::for_workspace_with_layout(
            &fixture.config.state_dir,
            lomo_workspace::LomoLayoutVersion::V2,
        );
        fs::create_dir_all(layout.history.join("heads")).value();
        fs::create_dir_all(layout.history.join("objects")).value();

        let memo_id = lomo_workspace::MemoId::parse("dddddddddddddddddddddddddddddddd").value();
        let fp = lomo_workspace::SourceFingerprint::of_bytes(b"already committed in db")
            .as_str()
            .to_owned();
        let mut control = ControlStore::open(&fixture.config.state_dir).value();
        control
            .append_history_revision(&lomo_store::AppendHistoryInput {
                memo_id: memo_id.as_str(),
                revision_seq: Some(1),
                revision_id: None,
                parent_id: None,
                created_at_ms: 1_700_000_000_001,
                updated_at_ms: 1_700_000_000_001,
                source_path: "2026_09_09.md",
                content: "already committed in db",
                content_fingerprint: &fp,
                pruned_at_ms: 1_700_000_000_001,
            })
            .value();
        let dummy_fp = lomo_workspace::SourceFingerprint::of_bytes(b"seed")
            .as_str()
            .to_owned();
        let seed_rev = lomo_workspace::HistoryRevisionV2::create(
            "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
            &[],
            "seed".to_owned(),
            &dummy_fp,
            "",
            1_700_000_000_000,
        )
        .value();
        lomo_workspace::write_history_revision(&layout, &seed_rev).value();
        lomo_workspace::write_history_head(
            &layout,
            &lomo_workspace::HistoryHead {
                memo_id: "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee".to_owned(),
                head_revision_id: seed_rev.revision_id.clone(),
            },
        )
        .value();
        control.import_legacy_lomo_dir(&legacy_lomo, 16).value();
        assert!(control.legacy_import_completed().value());
        drop(control);

        fs::create_dir_all(layout.history.join("heads")).value();
        lomo_workspace::write_history_head(
            &layout,
            &lomo_workspace::HistoryHead {
                memo_id: memo_id.as_str().to_owned(),
                head_revision_id: seed_rev.revision_id,
            },
        )
        .value();

        let session = fixture.open();
        session.settle_legacy_migration().value();
        assert!(!layout.history.exists());
        let check = ControlStore::open(&fixture.config.state_dir).value();
        assert_eq!(
            check
                .get_latest_history(memo_id.as_str())
                .value()
                .some()
                .content,
            "already committed in db"
        );
    }

    #[test]
    fn upgrade_preserves_21_legacy_history_revisions_so_next_edit_allocates_22() {
        let fixture = Fixture::new();
        let initial = fixture.open();
        let created = initial
            .create_memo(Fixture::request("base-create", "rev 1 body"))
            .value();
        initial.settle_workspace().value();
        drop(initial);

        let doc_rel = lomo_workspace::WorkspaceRelativePath::parse("2026_09_09.md").value();
        let existing_control = ControlStore::open(&fixture.config.state_dir).value();
        let id_map = existing_control
            .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_09_09.md")
            .value()
            .some();
        drop(existing_control);

        let md_bytes = fs::read(fixture.path()).value();
        let md_doc = lomo_workspace::parse_workspace_document(
            &lomo_workspace::SourceBytes::try_from_bytes(md_bytes).value(),
            "2026_09_09",
        )
        .value();
        let fp_doc = md_doc.source().fingerprint().as_str().to_owned();

        remove_control_db(&fixture.config.state_dir);
        fs::remove_dir_all(&fixture.config.cache_dir).value();
        fs::create_dir_all(&fixture.config.cache_dir).value();

        let id_rel =
            lomo_workspace::memo_identity_record_path(WorkspaceRootId::Notes, &doc_rel).value();
        let id_abs = fixture.config.state_dir.join(id_rel.as_str());
        fs::create_dir_all(id_abs.parent().some()).value();
        fs::write(&id_abs, id_map.encode().value()).value();
        let _layout = seed_legacy_history_chain(
            &fixture.config.state_dir,
            created.memo_id.as_str(),
            21,
            None,
        );

        let upgraded = fixture.open();
        upgraded.settle_legacy_migration().value();
        let before_edit = upgraded
            .projected_memo(created.memo_id.as_str())
            .value()
            .some();
        assert_eq!(before_edit.summary.content_revision, 21);

        let updated = upgraded
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("edit-after-21").value(),
                memo_id: created.memo_id.clone(),
                content: "edited body rev 22".to_owned(),
                expected_document_fingerprint: fp_doc,
                pending_promotes: Vec::new(),
            })
            .value();
        assert_eq!(updated.commit_result.content_revision, 22);

        let control = ControlStore::open(&fixture.config.state_dir).value();
        let retained = control
            .list_history_revisions(created.memo_id.as_str())
            .value();
        assert_eq!(retained.len(), 20);
        assert_eq!(retained.first().some().revision_seq, 22);
        assert_eq!(retained.last().some().revision_seq, 3);
    }

    #[test]
    fn open_for_presentation_migrates_and_cleans_legacy_tree_in_background() {
        let fixture = Fixture::new();
        let initial = fixture.open();
        let created = initial
            .create_memo(Fixture::request("bg-create", "bg initial"))
            .value();
        initial.settle_workspace().value();
        let mut expected_fp = initial
            .projected_memo(created.memo_id.as_str())
            .value()
            .some()
            .summary
            .file_fingerprint;
        for rev in 2..=21_u64 {
            let res = initial
                .update_memo(UpdateMemoRequest {
                    operation_id: OperationId::parse(&format!("bg-upd-{rev}")).value(),
                    memo_id: created.memo_id.clone(),
                    content: format!("bg rev {rev}"),
                    expected_document_fingerprint: expected_fp,
                    pending_promotes: Vec::new(),
                })
                .value();
            expected_fp = res.commit_result.file_fingerprint;
        }
        initial.settle_workspace().value();
        drop(initial);

        let doc_rel = lomo_workspace::WorkspaceRelativePath::parse("2026_09_09.md").value();
        let control = ControlStore::open(&fixture.config.state_dir).value();
        let id_map = control
            .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_09_09.md")
            .value()
            .some();
        drop(control);

        remove_control_db(&fixture.config.state_dir);
        let id_rel =
            lomo_workspace::memo_identity_record_path(WorkspaceRootId::Notes, &doc_rel).value();
        let id_abs = fixture.config.state_dir.join(id_rel.as_str());
        fs::create_dir_all(id_abs.parent().some()).value();
        fs::write(&id_abs, id_map.encode().value()).value();
        let layout = seed_legacy_history_chain(
            &fixture.config.state_dir,
            created.memo_id.as_str(),
            21,
            Some("bg initial"),
        );

        let executor: Arc<dyn PlatformActionExecutor> =
            Arc::<FsPlatformActionExecutor>::clone(&fixture.executor);
        let retained_session =
            WorkspaceSession::open_for_presentation(fixture.config, executor).value();
        assert!(!retained_session.projection_is_verified());
        // Retained presentation read succeeds immediately without waiting on synchronous migration.
        assert_eq!(
            retained_session
                .projected_memo(created.memo_id.as_str())
                .value()
                .some()
                .summary
                .content_revision,
            21
        );
        retained_session.settle_legacy_migration().value();
        assert!(!layout.history.exists());
        retained_session.rebuild_projection().value();
        let next = retained_session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("bg-upd-22").value(),
                memo_id: created.memo_id,
                content: "bg rev 22".to_owned(),
                expected_document_fingerprint: expected_fp,
                pending_promotes: Vec::new(),
            })
            .value();
        assert_eq!(next.commit_result.content_revision, 22);
    }
}
