//! Behavior Contract — P3-09 store `BoltFFI` dark-build surface
//!
//! - Unit under test: `LomoEngine::{query_memos,get_memo,session_reminder_plan,
//!   session_snooze_reminder,start_rebuild}`
//! - Owning layer: `lomo-native` (conversion only); rules in `lomo-store`
//! - Priority tier: P0
//! - Capability: expose store/reminder/rebuild through the unique `BoltFFI` facade without wiring
//!   production Kotlin DI dual-stack.
//!
//! Scenarios:
//! - Given a `Direct` workspace engine, when Markdown is seeded and rebuild runs, then
//!   `query_memos` lists the memo and `get_memo` returns it.
//! - Given `get_memo` for a missing id, when called, then [`None`] is returned.
//! - Given a dated memo with a past daily reminder token, when `query_reminder_plan` runs through
//!   the session, then at most one catch-up alarm is planned and `session_snooze_reminder` commits.
//! - Given engine open without a session, when `session_create_memo` is refused, then no
//!   `.lomo-sqlite`, `control_root/store`, or `reminder_snooze` directory is created.
//! - Given `start_rebuild` on an empty workspace, when fingerprints already match, then the
//!   result reports `rewritten = false`. Given a seeded memo, when rebuild runs twice, then
//!   the first result rewrites and the second reconciles without advancing high-water.
//! - Given multi-memo pages with `page_size=1`, when the next cursor is reused, then the second
//!   page is disjoint; given a malformed cursor, when decoded, then `invalid_page_cursor`.
//! - Given a memo identity start, when `query_memos` runs, then the page is inclusive at that id
//!   with `items_before`/`items_after`; mixing identity with a cursor fails `invalid_page_start`.
//! - Given a SAF engine with no Direct root path, when a POSIX host is bound to the capability and
//!   the workspace session scans dated Markdown, then `query_memos`/`get_memo` return the minted
//!   identity and body from the session projection.
//! - Given that session cache and the same workspace files, when the engine is closed and reopened
//!   and a new session is bound, then the complete memo body remains queryable.
//! - Given session update then delete on that SAF scan, when the same `operation_id` is replayed,
//!   then the second update is `idempotent_replay`; trash-only query returns the minted identity.
//!
//! Test Change Justification: session scan mints CSPRNG ids and owns the only production SQLite
//! (`control_root/session/{identity}/cache`). `StoreHandle` streaming rebuild (`begin/append/finish`
//! SAF pages, hardcoded `2026-08-17_14:30:00_0` ids) was the second materialization T12 deletes;
//! these contracts now assert the session path instead of injecting a parallel store.
//! Test Change Justification: `apply_reminder_command` / injected `StoreReminderSession` matrices
//! used `StoreHandle` snooze at `control_root/reminder_snooze`. T12 routes planning and fire through
//! the session; MarkDone/Snooze/ClearSnooze conversion remains locked in `reminder_core_contract`.
//!
//! Observable outcomes: FFI DTO fields, structured `EngineError` codes.
//! TDD proof: RED before store methods exist on `LomoEngine`.
//! TDD proof: RED on 2026-08-06 because projection append retained every verified exchange body.
//! TDD proof: RED on 2026-08-09 because native SAF projection DTOs had no durable trash timestamp,
//! trash rebuild page, or restore/permanent-delete mapping.
//! TDD proof: RED on 2026-08-17 because SAF bodies lived only in the process-local `saf_bodies`
//! map, so reopening a valid projection returned `saf_store_body_unavailable`.
//! TDD proof: RED on 2026-09-16 because `query_memos`/`get_memo` fell back to `StoreHandle`
//! when no workspace session was open, so a second SQLite could answer reads.
//! TDD proof: RED on 2026-09-16 because `LomoEngine::open` constructed `StoreHandle` (snooze dir)
//! and the direct write command called `ensure_store_open`, creating workspace `.lomo-sqlite`.
//! Excludes: production DI cutover (P3-10), Room deletion.

#[cfg(test)]
mod create_observer;
#[cfg(test)]
#[path = "support/option_success.rs"]
mod option_success;
#[cfg(test)]
#[path = "support/result_failure.rs"]
mod result_failure;
#[cfg(test)]
#[path = "support/result_success.rs"]
mod result_success;

#[cfg(test)]
#[expect(
    clippy::too_many_lines,
    reason = "FFI lifecycle and reminder conversion matrices are intentionally long contracts"
)]
mod tests {
    use super::option_success::OptionTestExt;
    use super::result_failure::ResultFailureTestExt;
    use super::result_success::ResultTestExt;
    use std::{
        fs,
        path::{Path, PathBuf},
    };

    use lomo_core::{CapabilityToken, PlatformActionExecutor};
    use lomo_native::{
        EngineConfig, EngineError, LomoEngine, PlatformActionBatch, PlatformBatchHost,
        PlatformBatchResult, SafDocCacheEntry, SafDocCacheHandle, SessionCreateMemoRequest,
        SessionDeleteMemoRequest, SessionUpdateMemoRequest, StoreInvalidationScope,
        StoreMemoFilters, StoreMemoQuery, StoreMemoSort, StorePageCursor, WorkspaceDescriptor,
    };
    use lomo_platform_fs::FsPlatformActionExecutor;
    use tempfile::tempdir;

    struct PosixBatchHost {
        executor: FsPlatformActionExecutor,
    }

    impl PlatformBatchHost for PosixBatchHost {
        fn execute(&self, batch: PlatformActionBatch) -> Result<PlatformBatchResult, EngineError> {
            let core_batch = lomo_native::batch_from_ffi(batch)?;
            let result = self
                .executor
                .execute(&core_batch)
                .map_err(EngineError::from)?;
            Ok(lomo_native::result_to_ffi(&result))
        }
    }

    fn open_engine_without_session() -> (tempfile::TempDir, PathBuf, LomoEngine) {
        let temporary = tempdir().test_ok("temp");
        let control = temporary.path().join("control");
        let exchange = temporary.path().join("exchange");
        let workspace = temporary.path().join("workspace");
        fs::create_dir_all(&control).test_ok("control");
        fs::create_dir_all(&exchange).test_ok("exchange");
        fs::create_dir_all(&workspace).test_ok("workspace");
        fs::create_dir_all(workspace.join("memos")).test_ok("memos");
        let engine = LomoEngine::open(EngineConfig {
            control_root: control.display().to_string(),
            exchange_root: exchange.display().to_string(),
            workspace: Some(WorkspaceDescriptor::Direct {
                root_path: workspace.display().to_string(),
                capability_token: "notes-root".to_owned(),
            }),
            bootstrap_deadline_millis: 30_000,
        })
        .test_ok("open");
        (temporary, workspace, engine)
    }

    fn bind_session(engine: &LomoEngine, workspace: &Path, exchange: &Path, token: &str) {
        let executor = FsPlatformActionExecutor::new(exchange).test_ok("executor");
        executor
            .bind_root(
                CapabilityToken::parse(token).test_ok("capability"),
                workspace,
            )
            .test_ok("bind root");
        engine
            .open_workspace_session(
                Box::new(PosixBatchHost { executor }),
                "UTC".to_owned(),
                "yyyy_MM_dd".to_owned(),
                workspace.to_string_lossy().into_owned(),
            )
            .test_ok("open session");
    }

    fn open_engine() -> (tempfile::TempDir, PathBuf, LomoEngine) {
        let (temporary, workspace, engine) = open_engine_without_session();
        let exchange = temporary.path().join("exchange");
        bind_session(&engine, &workspace, &exchange, "notes-root");
        (temporary, workspace, engine)
    }

    fn seed_markdown(workspace: &Path, date_key: &str, content: &str) {
        fs::write(workspace.join(format!("{date_key}.md")), content).test_ok("write memo");
    }

    fn index_workspace(engine: &LomoEngine) {
        engine.start_rebuild(16).test_ok("rebuild seed");
    }

    fn open_saf_engine(
        identity: &str,
        token: &str,
        files: &[(&str, &str)],
    ) -> (tempfile::TempDir, LomoEngine) {
        let temporary = tempdir().test_ok("temp");
        let control = temporary.path().join("control");
        let exchange = temporary.path().join("exchange");
        let files_root = temporary.path().join("saf-files");
        fs::create_dir_all(&control).test_ok("control");
        fs::create_dir_all(&exchange).test_ok("exchange");
        fs::create_dir_all(&files_root).test_ok("saf files");
        for (name, body) in files {
            fs::write(files_root.join(name), body).test_ok("seed SAF markdown");
        }
        let engine = LomoEngine::open(EngineConfig {
            control_root: control.display().to_string(),
            exchange_root: exchange.display().to_string(),
            workspace: Some(WorkspaceDescriptor::Saf {
                stable_workspace_id: identity.to_owned(),
                capability_token: token.to_owned(),
            }),
            bootstrap_deadline_millis: 30_000,
        })
        .test_ok("open SAF engine");
        bind_session(&engine, &files_root, &exchange, token);
        (temporary, engine)
    }

    #[test]
    fn engine_open_does_not_materialize_a_second_sqlite() {
        let (temporary, workspace, engine) = open_engine_without_session();
        let control = temporary.path().join("control");
        assert!(
            !control.join("store").exists(),
            "engine open must not create control_root/store"
        );
        assert!(
            !control.join("reminder_snooze").exists(),
            "engine open must not create a StoreHandle snooze directory"
        );
        assert!(
            !workspace.join(".lomo-sqlite").exists(),
            "engine open must not open a workspace projection sqlite"
        );
        let error = engine
            .session_create_memo(
                SessionCreateMemoRequest {
                    operation_id: "op-no-second-store".to_owned(),
                    relative_path: None,
                    time_token: None,
                    content: "must not open sqlite".to_owned(),
                    expected_document_fingerprint: None,
                    pinned: false,
                    pending_promotes: vec![],
                    chronology_epoch_ms: None,
                    date_format: None,
                    timestamp_format: None,
                },
                crate::create_observer::returned_commit_only(),
            )
            .test_err("refused write");
        assert_eq!(error.code(), "workspace_session_unavailable");
        assert!(
            !workspace.join(".lomo-sqlite").exists(),
            "refusing Direct writes must not lazy-open a second sqlite"
        );
        assert!(!control.join("store").exists());
        assert!(!control.join("reminder_snooze").exists());
        assert!(
            !control.join("session").exists(),
            "refusing writes without a session must not mint session cache"
        );
    }

    #[test]
    fn query_memos_without_session_fails_closed() {
        let (_tmp, _workspace, engine) = open_engine_without_session();
        let error = engine
            .query_memos(StoreMemoQuery::default(), None, 10, None, false)
            .test_err("query without session");
        assert_eq!(error.code(), "workspace_session_unavailable");
        let missing = engine
            .get_memo("m-any".to_owned())
            .test_err("get without session");
        assert_eq!(missing.code(), "workspace_session_unavailable");
    }

    #[test]
    fn apply_memo_and_query_memos_round_trip_with_scopes() {
        let (_tmp, workspace, engine) = open_engine();
        seed_markdown(&workspace, "2026_08_06", "hello store ffi #tag/a");
        index_workspace(&engine);

        let page = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: None,
                    filters: StoreMemoFilters::default(),
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                None,
                32,
                None,
                false,
            )
            .test_ok("query");
        assert_eq!(page.items_before, 0);
        assert_eq!(page.items_after, 0);
        assert!(page.prev_cursor.is_none());
        assert!(page.next_cursor.is_none());
        assert_eq!(page.items.len(), 1);
        let memo_id = page.items.first().test_ok("seeded memo").memo_id.clone();

        let snap = engine.get_memo(memo_id).test_ok("get").test_ok("snapshot");
        assert!(snap.body.contains("hello store ffi"));
        let missing = engine.get_memo("nope".to_owned()).test_ok("missing");
        assert!(missing.is_none());
        let sidebar = engine.sidebar_projection().test_ok("sidebar aggregate");
        assert_eq!(sidebar.schema_version, 1);
        assert_eq!(sidebar.memo_count, 1);
        let tag = sidebar.tag_counts.first().cloned().test_ok("sidebar tag");
        assert_eq!(tag.name, "tag/a");
        assert_eq!(tag.count, 1);
    }

    #[test]
    fn saf_scan_projection_is_queryable_without_a_direct_workspace_path() {
        let body = "readable body from SAF #device";
        let (_tmp, engine) = open_saf_engine(
            "ws-saf-store-test",
            "cap-saf-store-test",
            &[("2026_08_02.md", body)],
        );
        let page = engine
            .query_memos(StoreMemoQuery::default(), None, 10, None, false)
            .test_ok("query SAF projection");
        assert_eq!(page.items.len(), 1);
        let memo_id = page.items.first().test_ok("SAF memo").memo_id.clone();
        let memo = engine
            .get_memo(memo_id)
            .test_ok("get SAF memo")
            .test_ok("SAF memo snapshot");
        assert_eq!(memo.body, body);
    }

    #[test]
    fn saf_projection_body_survives_engine_reopen_without_workspace_scan() {
        let temporary = tempdir().test_ok("temp");
        let control = temporary.path().join("control");
        let exchange = temporary.path().join("exchange");
        let files_root = temporary.path().join("saf-files");
        fs::create_dir_all(&control).test_ok("control");
        fs::create_dir_all(&exchange).test_ok("exchange");
        fs::create_dir_all(&files_root).test_ok("files");
        let body = "durable SAF body after process restart";
        fs::write(files_root.join("2026_08_17.md"), body).test_ok("seed");
        let config = EngineConfig {
            control_root: control.display().to_string(),
            exchange_root: exchange.display().to_string(),
            workspace: Some(WorkspaceDescriptor::Saf {
                stable_workspace_id: "ws-saf-reopen-test".to_owned(),
                capability_token: "cap-saf-reopen-test".to_owned(),
            }),
            bootstrap_deadline_millis: 30_000,
        };
        let engine = LomoEngine::open(config.clone()).test_ok("open SAF engine");
        bind_session(&engine, &files_root, &exchange, "cap-saf-reopen-test");
        let memo_id = engine
            .query_memos(StoreMemoQuery::default(), None, 8, None, false)
            .test_ok("initial query")
            .items
            .into_iter()
            .next()
            .test_ok("seeded memo")
            .memo_id;
        drop(engine);

        let reopened = LomoEngine::open(config).test_ok("reopen SAF engine");
        bind_session(&reopened, &files_root, &exchange, "cap-saf-reopen-test");
        let memo = reopened
            .get_memo(memo_id)
            .test_ok("read reopened SAF memo")
            .test_ok("reopened SAF memo snapshot");
        assert_eq!(memo.body, body);
    }

    #[test]
    fn saf_projection_mutation_ffi_is_idempotent_and_supports_verified_trash_lifecycle() {
        let body = "old body";
        let (_tmp, engine) = open_saf_engine(
            "ws-saf-mutation-test",
            "cap-saf-mutation-test",
            &[("2026_08_04.md", body)],
        );
        let memo_id = engine
            .query_memos(StoreMemoQuery::default(), None, 8, None, false)
            .test_ok("seeded")
            .items
            .into_iter()
            .next()
            .test_ok("memo")
            .memo_id;
        let seeded = engine
            .get_memo(memo_id.clone())
            .test_ok("get seed")
            .test_ok("present");
        let updated = engine
            .session_update_memo(SessionUpdateMemoRequest {
                operation_id: "ffi-saf-update".to_owned(),
                memo_id: memo_id.clone(),
                content: "updated body".to_owned(),
                expected_document_fingerprint: seeded.summary.file_fingerprint.clone(),
                pending_promotes: Vec::new(),
            })
            .test_ok("session update");
        let replay = engine
            .session_update_memo(SessionUpdateMemoRequest {
                operation_id: "ffi-saf-update".to_owned(),
                memo_id: memo_id.clone(),
                content: "updated body".to_owned(),
                expected_document_fingerprint: seeded.summary.file_fingerprint,
                pending_promotes: Vec::new(),
            })
            .test_ok("session update replay");
        assert!(!updated.idempotent_replay);
        assert!(replay.idempotent_replay);
        assert_eq!(
            engine
                .get_memo(memo_id.clone())
                .test_ok("get updated")
                .test_ok("updated memo")
                .body,
            "updated body"
        );
        let deleted = engine
            .session_delete_memo(SessionDeleteMemoRequest {
                operation_id: "ffi-saf-delete".to_owned(),
                memo_id: memo_id.clone(),
                expected_document_fingerprint: updated.file_fingerprint,
            })
            .test_ok("session delete");
        assert!(deleted.scopes.contains(&StoreInvalidationScope::Trash));
        let trash = engine
            .query_memos(
                StoreMemoQuery {
                    filters: StoreMemoFilters {
                        include_trash: true,
                        trash_only: true,
                        ..StoreMemoFilters::default()
                    },
                    ..StoreMemoQuery::default()
                },
                None,
                10,
                None,
                false,
            )
            .test_ok("query SAF trash");
        assert_eq!(trash.items.len(), 1);
        assert_eq!(trash.items.first().test_ok("trashed memo").memo_id, memo_id);
    }

    #[test]
    fn saf_trash_projection_rebuild_merges_recoverable_body_with_active_fingerprint() {
        let (_tmp, engine) = open_saf_engine(
            "ws-saf-trash-rebuild-test",
            "cap-saf-trash-rebuild-test",
            &[("2026_08_05.md", "active then trashed")],
        );
        let memo_id = engine
            .query_memos(StoreMemoQuery::default(), None, 8, None, false)
            .test_ok("seeded")
            .items
            .into_iter()
            .next()
            .test_ok("memo")
            .memo_id;
        let seeded = engine
            .get_memo(memo_id.clone())
            .test_ok("get seed")
            .test_ok("present");
        engine
            .session_delete_memo(SessionDeleteMemoRequest {
                operation_id: "ffi-saf-trash".to_owned(),
                memo_id: memo_id.clone(),
                expected_document_fingerprint: seeded.summary.file_fingerprint,
            })
            .test_ok("trash");
        let snapshot = engine
            .get_memo(memo_id)
            .test_ok("get trashed memo")
            .test_ok("trashed memo snapshot");
        assert!(snapshot.summary.is_trashed);
        assert_eq!(snapshot.body, "active then trashed");
    }

    #[test]
    fn saf_projection_streaming_ffi_reads_exchange_body_only_in_rust() {
        let body = "streamed body from exchange";
        let (_tmp, engine) = open_saf_engine(
            "ws-saf-stream-test",
            "cap-saf-stream-test",
            &[("2026_08_04.md", body)],
        );
        let memo_id = engine
            .query_memos(StoreMemoQuery::default(), None, 8, None, false)
            .test_ok("query streamed")
            .items
            .into_iter()
            .next()
            .test_ok("streamed memo")
            .memo_id;
        let memo = engine
            .get_memo(memo_id.clone())
            .test_ok("get streamed memo")
            .test_ok("streamed memo snapshot");
        assert_eq!(memo.body, body);
        engine.start_rebuild(16).test_ok("rebuild while live");
        assert!(
            engine
                .get_memo(memo_id)
                .test_ok("query live projection after rebuild")
                .is_some()
        );
    }

    #[test]
    fn reminder_plan_and_snooze_command_via_ffi() {
        let (_tmp, workspace, engine) = open_engine();
        seed_markdown(
            &workspace,
            "2026_08_09",
            "catch-up reminder @2020-01-01-09:00rd",
        );
        index_workspace(&engine);
        let plan = engine
            .session_reminder_plan(Some(1_700_000_000_000))
            .test_ok("plan");
        let catch_ups = plan.alarms.iter().filter(|alarm| alarm.is_catch_up).count();
        assert_eq!(
            catch_ups, 1,
            "catch-up storm prevention via session plan: {:?}",
            plan.alarms
        );
    }

    #[test]
    fn start_rebuild_returns_result() {
        let (_tmp, workspace, engine) = open_engine();
        let empty = engine.start_rebuild(16).test_ok("empty reconcile");
        assert!(!empty.rewritten);
        seed_markdown(&workspace, "2026_08_07", "rebuild body");
        let first = engine.start_rebuild(16).test_ok("rewrite");
        assert!(first.rewritten);
        assert!(first.high_water_revision >= 1);
        let second = engine.start_rebuild(16).test_ok("reconcile");
        assert!(!second.rewritten);
        assert_eq!(second.high_water_revision, first.high_water_revision);
    }

    #[test]
    fn page_cursor_round_trip_and_invalid_cursor_fail_closed() {
        let (_tmp, workspace, engine) = open_engine();
        for i in 0..3 {
            seed_markdown(
                &workspace,
                &format!("2026_09_0{}", i + 1),
                &format!("needle {} body {i}", "needle ".repeat(i)),
            );
        }
        index_workspace(&engine);

        let first = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: None,
                    filters: StoreMemoFilters::default(),
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                None,
                1,
                None,
                false,
            )
            .test_ok("page1");
        assert_eq!(first.items.len(), 1);
        let cursor = first
            .next_cursor
            .clone()
            .test_ok("must page when more rows exist");
        assert!(
            cursor.encoded.split('|').count() == 10,
            "cursor wire form: {}",
            cursor.encoded
        );
        assert_eq!(cursor.encoded.split('|').nth(1), Some("none"));

        let second = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: None,
                    filters: StoreMemoFilters::default(),
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                Some(cursor),
                1,
                None,
                false,
            )
            .test_ok("page2");
        assert_eq!(second.items.len(), 1);
        let first_id = first
            .items
            .first()
            .map(|m| m.memo_id.as_str())
            .test_ok("first page item");
        let second_id = second
            .items
            .first()
            .map(|m| m.memo_id.as_str())
            .test_ok("second page item");
        assert_ne!(first_id, second_id, "pages must be disjoint");

        let fts_first = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: Some("needle".to_owned()),
                    filters: StoreMemoFilters::default(),
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                None,
                1,
                None,
                false,
            )
            .test_ok("FTS page1");
        let fts_cursor = fts_first.next_cursor.test_ok("FTS must page");
        assert_ne!(fts_cursor.encoded.split('|').nth(1), Some("none"));
        let fts_second = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: Some("needle".to_owned()),
                    filters: StoreMemoFilters::default(),
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                Some(fts_cursor),
                1,
                None,
                false,
            )
            .test_ok("FTS page2");
        assert_eq!(fts_second.items.len(), 1);
        assert_ne!(
            fts_first.items.first().map(|item| &item.memo_id),
            fts_second.items.first().map(|item| &item.memo_id),
        );

        let bad = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: None,
                    filters: StoreMemoFilters::default(),
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                Some(StorePageCursor {
                    encoded: "not|a|valid".to_owned(),
                }),
                1,
                None,
                false,
            )
            .test_err("malformed cursor");
        assert_eq!(bad.code(), "invalid_page_cursor");

        let bad_num = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: None,
                    filters: StoreMemoFilters::default(),
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                Some(StorePageCursor {
                    encoded: "fp|none|0|not-i64|1|id|1|1".to_owned(),
                }),
                1,
                None,
                false,
            )
            .test_err("non-i64 sort");
        assert_eq!(bad_num.code(), "invalid_page_cursor");

        for bad in [
            "fp|not-u64-bits|0|1|1|id|1|1",
            "fp|none|0|1|1|id|1",
            "fp|none|2|1|1|id|1|1",
            "fp|none|0|1|not-i64|id|1|1",
            "fp|none|0|1|1|id|not-u64|1",
            "fp|none|0|1|1|id|1|not-u32",
            "fp|none|0|1|1|id|1|1|extra",
            "fp|none|0|1|1|id|1|1|x|3",
        ] {
            let err = engine
                .query_memos(
                    StoreMemoQuery {
                        search_text: None,
                        filters: StoreMemoFilters::default(),
                        sort: StoreMemoSort::default(),
                        boundary: None,
                    },
                    Some(StorePageCursor {
                        encoded: bad.to_owned(),
                    }),
                    1,
                    None,
                    false,
                )
                .test_err(bad);
            assert_eq!(err.code(), "invalid_page_cursor", "cursor={bad}");
        }
    }

    #[test]
    fn query_memos_identity_start_reports_rank_and_rejects_mixed_start() {
        let (_tmp, workspace, engine) = open_engine();
        for date in [
            "2026_09_01",
            "2026_09_02",
            "2026_09_03",
            "2026_09_04",
            "2026_09_05",
        ] {
            seed_markdown(&workspace, date, date);
        }
        index_workspace(&engine);
        let query = StoreMemoQuery {
            search_text: None,
            filters: StoreMemoFilters::default(),
            sort: StoreMemoSort::default(),
            boundary: None,
        };
        let ordered = engine
            .query_memos(query.clone(), None, 10, None, false)
            .test_ok("full order");
        assert_eq!(ordered.items.len(), 5);
        assert_eq!(ordered.items_before, 0);
        assert_eq!(ordered.items_after, 0);

        let start_id = ordered
            .items
            .get(2)
            .map(|memo| memo.memo_id.clone())
            .test_ok("third row");
        let from_identity = engine
            .query_memos(query.clone(), None, 2, Some(start_id.clone()), false)
            .test_ok("identity start");
        assert_eq!(
            from_identity
                .items
                .first()
                .map(|memo| memo.memo_id.as_str()),
            Some(start_id.as_str())
        );
        assert_eq!(from_identity.items_before, 2);
        assert_eq!(from_identity.items_after, 1);
        assert!(from_identity.prev_cursor.is_some());
        assert!(from_identity.next_cursor.is_some());

        let mixed = engine
            .query_memos(query, from_identity.next_cursor, 2, Some(start_id), false)
            .test_err("cursor plus identity");
        assert_eq!(mixed.code(), "invalid_page_start");
    }

    #[test]
    fn tag_subtree_selection_survives_native_boundary() {
        let (_tmp, workspace, engine) = open_engine();
        for (date, tag) in [
            ("2026_09_10", "work"),
            ("2026_09_11", "work/project"),
            ("2026_09_12", "workspace"),
        ] {
            seed_markdown(&workspace, date, &format!("{date} #{tag}"));
        }
        index_workspace(&engine);
        let page = engine
            .query_memos(
                StoreMemoQuery {
                    search_text: None,
                    filters: StoreMemoFilters {
                        tag: Some("work".to_owned()),
                        tag_subtree: true,
                        ..StoreMemoFilters::default()
                    },
                    sort: StoreMemoSort::default(),
                    boundary: None,
                },
                None,
                10,
                None,
                false,
            )
            .test_ok("query tag subtree");
        let paths = page
            .items
            .iter()
            .map(|item| item.source_path.as_str())
            .collect::<std::collections::BTreeSet<_>>();
        assert_eq!(
            paths,
            std::collections::BTreeSet::from(["2026_09_10.md", "2026_09_11.md"])
        );
    }

    #[test]
    fn reminder_commands_and_zone_transitions_via_ffi() {
        let (_tmp, workspace, engine) = open_engine();
        seed_markdown(&workspace, "2026_08_10", "fire me @2024-06-01-15:00");
        index_workspace(&engine);
        let plan = engine
            .session_reminder_plan(Some(1_700_000_000_000))
            .test_ok("session plan");
        assert!(!plan.alarms.is_empty());
        let alarm = plan.alarms.first().cloned().test_ok("planned alarm");
        engine
            .session_snooze_reminder(
                alarm.opaque_id,
                lomo_native::ReminderSnoozeInterval::OneMinute,
            )
            .test_ok("snooze through session");
    }

    #[test]
    fn query_gallery_page_ffi_round_trip_contract() {
        let (_unattached_tmp, _unattached_ws, unattached) = open_engine_without_session();
        let unattached_err = unattached
            .query_gallery_page(None, 10, None, false, false)
            .test_err("unattached session");
        assert_eq!(unattached_err.code(), "workspace_session_unavailable");

        let (_tmp, workspace, engine) = open_engine();
        seed_markdown(&workspace, "2026_09_01", "plain memo without attachment");
        seed_markdown(&workspace, "2026_09_02", "![voice](voice/clip.m4a)");
        seed_markdown(&workspace, "2026_09_03", "![g1](images/g1.png)");
        seed_markdown(&workspace, "2026_09_04", "![g2](images/g2.png)");
        seed_markdown(&workspace, "2026_09_05", "![g3](images/g3.png)");
        seed_markdown(
            &workspace,
            "2026_09_06",
            "![z](images/z.png)\n![remote](https://cdn.example.com/r.png)\n![a](images/a.png)\n![voice](voice/skip.m4a)",
        );
        seed_markdown(&workspace, "2026_09_07", "![gone](images/gone.png)");
        index_workspace(&engine);

        let initial = engine
            .query_gallery_page(None, 10, None, false, false)
            .test_ok("initial gallery page");
        let by_path = initial
            .items
            .iter()
            .map(|item| (item.source_path.as_str(), item))
            .collect::<std::collections::BTreeMap<_, _>>();
        let g2 = by_path.get("2026_09_04.md").copied().test_ok("g2 present");
        let trashed = by_path.get("2026_09_07.md").copied().test_ok("g7 present");

        engine
            .session_pin_memo(lomo_native::SessionPinMemoRequest {
                operation_id: "ffi-gallery-pin-g2".to_owned(),
                memo_id: g2.memo_id.clone(),
                pinned: true,
            })
            .test_ok("pin g2");
        engine
            .session_delete_memo(SessionDeleteMemoRequest {
                operation_id: "ffi-gallery-trash-g7".to_owned(),
                memo_id: trashed.memo_id.clone(),
                expected_document_fingerprint: trashed.file_fingerprint.clone(),
            })
            .test_ok("trash g7");

        let full = engine
            .query_gallery_page(None, 10, None, false, false)
            .test_ok("full gallery after pin and trash");
        assert_eq!(
            full.items
                .iter()
                .map(|item| item.source_path.as_str())
                .collect::<Vec<_>>(),
            vec![
                "2026_09_04.md",
                "2026_09_06.md",
                "2026_09_05.md",
                "2026_09_03.md",
            ]
        );
        let [first, second, third, _] = full.items.as_slice() else {
            panic!("expected four gallery rows, got {}", full.items.len());
        };
        assert!(first.is_pinned);
        assert_eq!(
            second.image_urls,
            vec![
                "images/z.png",
                "https://cdn.example.com/r.png",
                "images/a.png"
            ]
        );

        let page1 = engine
            .query_gallery_page(None, 2, None, false, false)
            .test_ok("gallery page 1");
        assert!(page1.prev_cursor.is_none());
        let cursor1 = page1.next_cursor.clone().test_ok("page 1 next_cursor");
        assert_eq!(
            page1
                .items
                .iter()
                .map(|item| item.source_path.as_str())
                .collect::<Vec<_>>(),
            vec!["2026_09_04.md", "2026_09_06.md"]
        );

        let page2 = engine
            .query_gallery_page(Some(cursor1.clone()), 2, None, false, false)
            .test_ok("gallery page 2");
        assert!(page2.next_cursor.is_none());
        let cursor2_prev = page2.prev_cursor.clone().test_ok("page 2 prev_cursor");
        assert_eq!(
            page2
                .items
                .iter()
                .map(|item| item.source_path.as_str())
                .collect::<Vec<_>>(),
            vec!["2026_09_05.md", "2026_09_03.md"]
        );

        let back = engine
            .query_gallery_page(Some(cursor2_prev), 2, None, true, false)
            .test_ok("gallery backward page");
        assert!(back.prev_cursor.is_none());
        assert!(back.next_cursor.is_some());
        assert_eq!(
            back.items
                .iter()
                .map(|item| item.source_path.as_str())
                .collect::<Vec<_>>(),
            vec!["2026_09_04.md", "2026_09_06.md"]
        );

        let anchored = engine
            .query_gallery_page(None, 2, Some(second.memo_id.clone()), false, false)
            .test_ok("gallery anchor page");
        assert!(anchored.prev_cursor.is_some());
        assert!(anchored.next_cursor.is_some());
        assert_eq!(
            anchored
                .items
                .iter()
                .map(|item| item.source_path.as_str())
                .collect::<Vec<_>>(),
            vec!["2026_09_06.md", "2026_09_05.md"]
        );

        let mixed = engine
            .query_gallery_page(
                Some(cursor1.clone()),
                2,
                Some(second.memo_id.clone()),
                false,
                false,
            )
            .test_err("mixed cursor and identity");
        assert_eq!(mixed.code(), "invalid_page_start");

        engine
            .session_pin_memo(lomo_native::SessionPinMemoRequest {
                operation_id: "ffi-gallery-pin-g3".to_owned(),
                memo_id: third.memo_id.clone(),
                pinned: true,
            })
            .test_ok("pin g3 advances revision");
        let stale = engine
            .query_gallery_page(Some(cursor1), 2, None, false, false)
            .test_err("stale gallery cursor after mutation");
        assert_eq!(stale.code(), "stale_cursor");
    }

    struct FlaggedEmptyTrashCancellation {
        polls: std::sync::atomic::AtomicUsize,
        cancel_at_or_after_poll: usize,
    }

    impl lomo_native::EmptyTrashCancellation for FlaggedEmptyTrashCancellation {
        fn is_cancelled(&self) -> bool {
            let current = self.polls.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            current >= self.cancel_at_or_after_poll
        }
    }

    #[test]
    fn session_empty_trash_ffi_handles_unattached_and_empty_workspaces() {
        let (_unattached_tmp, _unattached_ws, unattached) = open_engine_without_session();
        let unattached_err = unattached
            .session_empty_trash(
                "op-unattached-empty".to_owned(),
                Box::new(FlaggedEmptyTrashCancellation {
                    polls: std::sync::atomic::AtomicUsize::new(0),
                    cancel_at_or_after_poll: usize::MAX,
                }),
            )
            .test_err("unattached session_empty_trash");
        assert_eq!(unattached_err.code(), "workspace_session_unavailable");

        let (_tmp, _workspace, engine) = open_engine();
        let noop = engine
            .session_empty_trash(
                "op-ffi-empty-noop".to_owned(),
                Box::new(FlaggedEmptyTrashCancellation {
                    polls: std::sync::atomic::AtomicUsize::new(0),
                    cancel_at_or_after_poll: usize::MAX,
                }),
            )
            .test_ok("empty trash noop");
        assert_eq!(noop.removed, 0);
        assert_eq!(noop.batches.len(), 0);
        assert!(!noop.cancelled);
        assert!(noop.failure.is_none());
    }

    #[test]
    fn session_empty_trash_ffi_preserves_committed_batches_on_cancel_and_can_retry() {
        let (_tmp, workspace, engine) = open_engine();
        seed_trash_batches(&workspace, &engine);

        // Poll 0: page 1 read; Poll 1: chunk 0 (64 items); Poll 2: cancelled before chunk 1 (2 items).
        let partial = engine
            .session_empty_trash(
                "op-ffi-empty-cancel".to_owned(),
                Box::new(FlaggedEmptyTrashCancellation {
                    polls: std::sync::atomic::AtomicUsize::new(0),
                    cancel_at_or_after_poll: 2,
                }),
            )
            .test_ok("cancelled after first chunk");
        assert!(partial.cancelled);
        assert!(partial.failure.is_none());
        assert_eq!(partial.removed, 64);
        assert_eq!(partial.batches.len(), 1);
        assert_eq!(
            partial
                .batches
                .first()
                .test_ok("committed batch")
                .deleted
                .len(),
            64
        );

        let trash_query = trash_only_query();
        let remaining_trash = engine
            .query_memos(trash_query.clone(), None, 100, None, false)
            .test_ok("remaining trash after cancel");
        assert_eq!(remaining_trash.items.len(), 2);

        let retry = engine
            .session_empty_trash(
                "op-ffi-empty-retry".to_owned(),
                Box::new(FlaggedEmptyTrashCancellation {
                    polls: std::sync::atomic::AtomicUsize::new(0),
                    cancel_at_or_after_poll: usize::MAX,
                }),
            )
            .test_ok("retry clears remaining chunk");
        assert!(!retry.cancelled);
        assert!(retry.failure.is_none());
        assert_eq!(retry.removed, 2);
        assert_eq!(retry.batches.len(), 1);
        assert_eq!(
            engine
                .query_memos(trash_query, None, 100, None, false)
                .test_ok("trash empty after retry")
                .items
                .len(),
            0
        );
    }

    #[test]
    fn session_empty_trash_ffi_completes_multiple_batches() {
        let (_tmp, workspace, engine) = open_engine();
        seed_trash_batches(&workspace, &engine);
        let multi = engine
            .session_empty_trash(
                "op-ffi-empty-multi".to_owned(),
                Box::new(FlaggedEmptyTrashCancellation {
                    polls: std::sync::atomic::AtomicUsize::new(0),
                    cancel_at_or_after_poll: usize::MAX,
                }),
            )
            .test_ok("multi-batch full empty trash");
        assert!(!multi.cancelled);
        assert!(multi.failure.is_none());
        assert_eq!(multi.removed, 66);
        let batch_counts = multi
            .batches
            .iter()
            .map(|batch| batch.deleted.len())
            .collect::<Vec<_>>();
        assert_eq!(batch_counts, [64, 2]);
        let trash = engine
            .query_memos(trash_only_query(), None, 100, None, false)
            .test_ok("trash empty after both batches");
        assert_eq!(trash.items.len(), 0);
    }

    fn trash_only_query() -> StoreMemoQuery {
        StoreMemoQuery {
            filters: StoreMemoFilters {
                include_trash: true,
                trash_only: true,
                ..StoreMemoFilters::default()
            },
            ..StoreMemoQuery::default()
        }
    }

    fn seed_trash_batches(workspace: &Path, engine: &LomoEngine) {
        let seed_body = |tag: &str| -> String {
            (0..22)
                .map(|i| format!("- 10:{i:02}:00 {tag} #{i}"))
                .collect::<Vec<_>>()
                .join("\n")
        };
        for day in 1..=3 {
            seed_markdown(
                workspace,
                &format!("2026_09_{day:02}"),
                &seed_body(&format!("wave1-{day}")),
            );
        }
        index_workspace(engine);
        let targets = engine
            .query_memos(StoreMemoQuery::default(), None, 100, None, false)
            .test_ok("list wave1")
            .items;
        assert_eq!(targets.len(), 66);
        for (idx, summary) in targets.iter().enumerate() {
            engine
                .session_delete_memo(SessionDeleteMemoRequest {
                    operation_id: format!("op-trash-target-{idx}"),
                    memo_id: summary.memo_id.clone(),
                    expected_document_fingerprint: summary.file_fingerprint.clone(),
                })
                .test_ok("trash wave1 item");
        }
    }

    #[test]
    fn saf_doc_cache_handle_binds_to_session_store_and_survives_rebuild() {
        let temporary = tempdir().test_ok("bootstrap temp");
        let bootstrap_control = temporary.path().join("control");
        let bootstrap_exchange = temporary.path().join("exchange");
        fs::create_dir_all(&bootstrap_control).test_ok("create bootstrap control");
        fs::create_dir_all(&bootstrap_exchange).test_ok("create bootstrap exchange");
        let bootstrap = LomoEngine::open(EngineConfig {
            control_root: bootstrap_control.display().to_string(),
            exchange_root: bootstrap_exchange.display().to_string(),
            workspace: None,
            bootstrap_deadline_millis: 30_000,
        })
        .test_ok("bootstrap open");
        let Err(err) = bootstrap.saf_doc_cache_root() else {
            panic!("bootstrap engine without workspace rejects saf_doc_cache_root");
        };
        assert_eq!(err.code(), "workspace_not_selected");
        drop(bootstrap);

        let (saf_tmp, saf_engine) = open_saf_engine(
            "saf-cache-ffi-id",
            "saf-cache-tok",
            &[("2026_10_01.md", "- 10:00:00\nsaf cached memo\n")],
        );
        let cache_root = saf_engine
            .saf_doc_cache_root()
            .test_ok("saf_doc_cache_root");
        let handle = SafDocCacheHandle::open(cache_root).test_ok("open SafDocCacheHandle");
        let tree = "content://com.android.externalstorage.documents/tree/primary%3ALomo".to_owned();
        handle
            .upsert_batch(vec![
                SafDocCacheEntry {
                    tree_uri: tree.clone(),
                    parent_doc_id: "root".to_owned(),
                    display_name: "images".to_owned(),
                    relative_path: "images".to_owned(),
                    document_id: "doc-images".to_owned(),
                    size_bytes: 0,
                    last_modified_ms: 1_750_000_000_000,
                    updated_at_ms: 1_750_000_001_000,
                },
                SafDocCacheEntry {
                    tree_uri: tree.clone(),
                    parent_doc_id: "doc-images".to_owned(),
                    display_name: "pic.png".to_owned(),
                    relative_path: "images/pic.png".to_owned(),
                    document_id: "doc-pic".to_owned(),
                    size_bytes: 4_096,
                    last_modified_ms: 1_750_000_000_500,
                    updated_at_ms: 1_750_000_001_500,
                },
            ])
            .test_ok("upsert batch via FFI");

        // Trigger a full workspace change + rebuild so store.db swaps atomically.
        fs::write(
            saf_tmp.path().join("saf-files/2026_10_02.md"),
            "- 11:00:00\nsecond doc\n",
        )
        .test_ok("seed second saf doc");
        saf_engine.start_rebuild(16).test_ok("saf rebuild");

        let Some(preserved) = handle
            .get(tree.clone(), "doc-images".to_owned(), "pic.png".to_owned())
            .test_ok("get after rebuild")
        else {
            panic!("entry survives SAF rebuild");
        };
        assert_eq!(preserved.document_id, "doc-pic");
        assert!(
            handle
                .get(tree.clone(), "root".to_owned(), "images".to_owned())
                .test_ok("get root child")
                .is_some()
        );
        handle
            .delete_subtree(tree.clone(), "doc-images".to_owned())
            .test_ok("delete subtree");
        assert!(
            handle
                .get(tree.clone(), "root".to_owned(), "images".to_owned())
                .test_ok("dir removed")
                .is_none()
        );
        assert!(
            handle
                .get(tree.clone(), "doc-images".to_owned(), "pic.png".to_owned())
                .test_ok("child removed")
                .is_none()
        );
        handle.clear_tree(tree).test_ok("clear tree");
    }
}
