#[cfg(test)]
mod tests {

    use std::fs;
    use std::path::PathBuf;
    use std::sync::{Arc, Barrier};

    use lomo_core::{
        CapabilityToken, EngineConfig, EngineState, ErrorCategory, JobStep, ListingView,
        LomoEngine, PlatformAction, WorkspaceDescriptor, WorkspaceId,
    };
    use sha2::{Digest, Sha256};
    use tempfile::tempdir;

    use crate::failure_support::ResultFailureTestExt;
    use crate::option_support::OptionTestExt;
    use crate::support::ResultTestExt;

    struct Fixture {
        _temporary: tempfile::TempDir,
        config: EngineConfig,
    }

    impl Fixture {
        fn new() -> Self {
            let temporary = tempdir().must_succeed("temporary root");
            let control = temporary.path().join("control");
            let exchange = temporary.path().join("exchange");
            let workspace = temporary.path().join("workspace");
            fs::create_dir(&control).must_succeed("control root");
            fs::create_dir(&exchange).must_succeed("exchange root");
            fs::create_dir(&workspace).must_succeed("workspace root");
            let descriptor = WorkspaceDescriptor::direct(
                workspace,
                CapabilityToken::parse("notes-root").must_succeed("direct capability"),
            )
            .must_succeed("workspace descriptor");
            let config = EngineConfig::new(control, exchange, Some(descriptor))
                .must_succeed("engine config");
            Self {
                _temporary: temporary,
                config,
            }
        }
    }

    fn lock_dir(config: &EngineConfig) -> PathBuf {
        config
            .journal_path()
            .must_succeed("configured workspace journal")
            .parent()
            .must_succeed("workspace control directory")
            .join("engine.lock")
    }

    fn owner_record(config: &EngineConfig) -> serde_json::Value {
        let bytes = fs::read(lock_dir(config).join("owner.json")).must_succeed("owner record");
        serde_json::from_slice(&bytes).must_succeed("owner record JSON")
    }

    fn write_owner_record(config: &EngineConfig, record: &serde_json::Value) {
        let bytes = serde_json::to_vec(record).must_succeed("owner record encoding");
        fs::write(lock_dir(config).join("owner.json"), bytes).must_succeed("owner record write");
    }

    /// Replaces one owner-record field, failing loudly when the record is not a JSON object.
    fn set_owner_field(record: &mut serde_json::Value, key: &str, value: &str) {
        record
            .as_object_mut()
            .must_succeed("owner record object")
            .insert(key.to_owned(), serde_json::Value::String(value.to_owned()));
    }

    fn owner_nonce(config: &EngineConfig) -> String {
        owner_record(config)
            .get("nonce")
            .must_succeed("owner nonce field")
            .as_str()
            .must_succeed("owner nonce string")
            .to_owned()
    }

    #[test]
    fn workspace_lock_is_exclusive_and_released_with_the_owner() {
        let fixture = Fixture::new();
        let first = LomoEngine::open(fixture.config.clone()).must_succeed("first engine");

        let error = LomoEngine::open(fixture.config.clone()).must_fail("second engine must fail");
        assert_eq!(error.category(), ErrorCategory::Busy);
        assert_eq!(error.code(), "workspace_busy");

        drop(first);
        let reopened =
            LomoEngine::open(fixture.config).must_succeed("lock released after owner drop");
        assert!(matches!(reopened.state(), EngineState::Ready { .. }));
    }

    #[test]
    fn workspace_lock_nonce_is_nondeterministic_and_never_degenerate() {
        // CSPRNG pin: successive owners mint distinct nonces and never publish the digest of a
        // degenerate all-zero fill. This is the contract `getrandom::fill` must preserve.
        let fixture = Fixture::new();
        let first = LomoEngine::open(fixture.config.clone()).must_succeed("first engine");
        let first_nonce = owner_nonce(&fixture.config);
        drop(first);
        let _second = LomoEngine::open(fixture.config.clone()).must_succeed("second engine");
        let second_nonce = owner_nonce(&fixture.config);

        assert_eq!(first_nonce.len(), 64);
        assert!(first_nonce.bytes().all(|b| b.is_ascii_hexdigit()));
        assert_ne!(first_nonce, second_nonce);
        let degenerate = lomo_core::hex_encode(&Sha256::digest([0_u8; 16]));
        assert_ne!(first_nonce, degenerate);
        assert_ne!(second_nonce, degenerate);
    }

    #[test]
    fn fresh_incomplete_workspace_lock_is_busy_instead_of_reclaimed() {
        let fixture = Fixture::new();
        let lock = lock_dir(&fixture.config);
        fs::create_dir_all(&lock).must_succeed("fresh incomplete lock");

        let error = LomoEngine::open(fixture.config)
            .must_fail("fresh incomplete creator must retain authority");

        assert_eq!(error.category(), ErrorCategory::Busy);
        assert_eq!(error.code(), "workspace_busy");
        assert!(lock.is_dir());
    }

    #[test]
    fn old_owner_drop_preserves_a_replacement_nonce() {
        let fixture = Fixture::new();
        let first = LomoEngine::open(fixture.config.clone()).must_succeed("first engine");
        let mut replacement = owner_record(&fixture.config);
        set_owner_field(&mut replacement, "nonce", &"f".repeat(32));
        write_owner_record(&fixture.config, &replacement);

        drop(first);

        assert!(lock_dir(&fixture.config).is_dir());
        assert_eq!(owner_record(&fixture.config), replacement);
    }

    #[test]
    fn reused_pid_with_different_start_identity_is_reclaimed() {
        let fixture = Fixture::new();
        let first = LomoEngine::open(fixture.config.clone()).must_succeed("first engine");
        let mut reused = owner_record(&fixture.config);
        set_owner_field(&mut reused, "nonce", &"e".repeat(32));
        set_owner_field(
            &mut reused,
            "process_start_identity",
            "different-boot:different-start",
        );
        write_owner_record(&fixture.config, &reused);
        drop(first);

        let reopened = LomoEngine::open(fixture.config)
            .must_succeed("PID reuse must not preserve stale ownership");

        assert!(matches!(reopened.state(), EngineState::Ready { .. }));
    }

    #[test]
    fn concurrent_stale_reclaim_has_exactly_one_owner() {
        let fixture = Fixture::new();
        let lock = lock_dir(&fixture.config);
        fs::create_dir_all(&lock).must_succeed("stale lock directory");
        fs::write(
            lock.join("owner.json"),
            br#"{"pid":4294967294,"process_start_identity":"dead-boot:1","nonce":"00000000000000000000000000000000","created_unix_millis":1}"#,
        )
        .must_succeed("stale owner record");
        let start = Arc::new(Barrier::new(3));
        let finish = Arc::new(Barrier::new(2));
        // Both reclaimers must be spawned before any is joined, so the barrier can release them
        // into the same reclaim window.
        let mut handles = Vec::with_capacity(2);
        for _ in 0..2 {
            let config = fixture.config.clone();
            let start = Arc::clone(&start);
            let finish = Arc::clone(&finish);
            handles.push(std::thread::spawn(move || {
                start.wait();
                let result = LomoEngine::open(config);
                finish.wait();
                result
            }));
        }
        start.wait();
        let mut results = Vec::with_capacity(handles.len());
        for handle in handles {
            results.push(handle.join().must_succeed("reclaimer thread"));
        }

        assert_eq!(results.iter().filter(|result| result.is_ok()).count(), 1);
        assert_eq!(results.iter().filter(|result| result.is_err()).count(), 1);
        for error in results.iter().filter_map(|result| result.as_ref().err()) {
            assert_eq!(error.category(), ErrorCategory::Busy);
            assert_eq!(error.code(), "workspace_busy");
        }
    }

    #[test]
    fn saf_capability_rotation_preserves_lock_and_journal_identity() {
        let temporary = tempdir().must_succeed("temporary root");
        let control = temporary.path().join("control");
        let exchange = temporary.path().join("exchange");
        fs::create_dir(&control).must_succeed("control root");
        fs::create_dir(&exchange).must_succeed("exchange root");
        let stable_identity =
            WorkspaceId::parse("ws-saf-primary-lomo").must_succeed("stable SAF identity");
        let first_config = EngineConfig::new(
            &control,
            &exchange,
            Some(WorkspaceDescriptor::saf(
                stable_identity.clone(),
                CapabilityToken::parse("cap-process-one").must_succeed("first capability"),
            )),
        )
        .must_succeed("first engine config");
        let rotated_config = EngineConfig::new(
            control,
            exchange,
            Some(WorkspaceDescriptor::saf(
                stable_identity,
                CapabilityToken::parse("cap-process-two").must_succeed("rotated capability"),
            )),
        )
        .must_succeed("rotated engine config");

        let first = LomoEngine::open(first_config).must_succeed("first SAF engine");
        let EngineState::Opening { job_id: first_job } = first.state() else {
            panic!("SAF engine must retain an opening bootstrap job");
        };
        let busy = LomoEngine::open(rotated_config.clone())
            .must_fail("rotated capability must not bypass the workspace lock");
        assert_eq!(busy.category(), ErrorCategory::Busy);
        assert_eq!(busy.code(), "workspace_busy");

        drop(first);
        let reopened = LomoEngine::open(rotated_config)
            .must_succeed("rotated capability must reopen the same workspace");
        let EngineState::Opening {
            job_id: reopened_job,
        } = reopened.state()
        else {
            panic!("reopened SAF engine must recover its bootstrap job");
        };
        assert_eq!(reopened_job, first_job);
        let JobStep::NeedsPlatformBatch { batch } = reopened
            .poll_job(&reopened_job)
            .must_succeed("resumed probe")
        else {
            panic!("expected resumed bootstrap actions");
        };
        assert!(batch.actions().iter().any(|action| matches!(
            action,
            PlatformAction::ListChildren { capability, view: ListingView::Notes, .. }
                if capability.as_str() == "cap-process-two"
        )));
    }

    #[test]
    fn workspace_lock_reclaims_stale_owner_from_dead_pid() {
        // Pure-safe create_dir+pid lock: a leftover lock dir with a non-existent owner pid must
        // be reclaimable so process death does not permanently brick the workspace.
        let fixture = Fixture::new();
        let first = LomoEngine::open(fixture.config.clone()).must_succeed("seed journal + lock");
        let journal_path = fixture
            .config
            .journal_path()
            .must_succeed("configured workspace journal");
        let lock_dir = journal_path
            .parent()
            .must_succeed("journal parent")
            .join("engine.lock");
        drop(first);

        // Recreate a stale lock as if the owner process died without Drop.
        fs::create_dir(&lock_dir).must_succeed("stale lock dir");
        fs::write(
            lock_dir.join("owner.json"),
            br#"{"pid":4294967294,"process_start_identity":"dead-boot:1","nonce":"00000000000000000000000000000000","created_unix_millis":1}"#,
        )
        .must_succeed("dead owner record");

        let reopened = LomoEngine::open(fixture.config)
            .must_succeed("stale lock with dead owner must reclaim");
        assert!(matches!(reopened.state(), EngineState::Ready { .. }));
    }

    #[test]
    fn workspace_lock_reclaims_claim_abandoned_by_dead_process() {
        let fixture = Fixture::new();
        let first = LomoEngine::open(fixture.config.clone()).must_succeed("seed journal + lock");
        let lock = lock_dir(&fixture.config);
        let control = lock
            .parent()
            .must_succeed("workspace control directory")
            .to_path_buf();
        drop(first);

        fs::create_dir(&lock).must_succeed("stale lock directory");
        let dead_owner =
            br#"{"pid":4294967294,"process_start_identity":"dead-boot:1","nonce":"00000000000000000000000000000000","created_unix_millis":1}"#;
        fs::write(lock.join("owner.json"), dead_owner).must_succeed("stale lock owner");
        let stale_claim = control.join("engine.lock.reclaim");
        fs::create_dir(&stale_claim).must_succeed("stale reclaim claim directory");
        fs::write(stale_claim.join("owner.json"), dead_owner).must_succeed("stale reclaim owner");

        let reopened = LomoEngine::open(fixture.config)
            .must_succeed("dead reclaim claim must not brick the workspace");

        assert!(matches!(reopened.state(), EngineState::Ready { .. }));
        assert!(!stale_claim.exists());
    }

    #[test]
    fn direct_bootstrap_is_durable_without_creating_a_domain_revision() {
        let fixture = Fixture::new();
        let journal_path = fixture
            .config
            .journal_path()
            .must_succeed("configured workspace journal");
        let first = LomoEngine::open(fixture.config.clone()).must_succeed("first engine");
        let first_sequence = match first.state() {
            EngineState::Ready {
                core_revision,
                event_sequence,
            } => {
                assert_eq!(core_revision.get(), 0);
                event_sequence.get()
            }
            EngineState::AwaitingWorkspaceSelection
            | EngineState::Opening { .. }
            | EngineState::ReadOnlyRecovery { .. }
            | EngineState::ShuttingDown => {
                panic!("direct workspace must be ready, got {:?}", first.state())
            }
        };
        drop(first);

        let committed = fs::read(&journal_path).must_succeed("committed journal");
        fs::write(
            journal_path.with_extension("candidate"),
            b"uncommitted candidate",
        )
        .must_succeed("orphan candidate");

        let reopened = LomoEngine::open(fixture.config).must_succeed("reopen committed state");
        match reopened.state() {
            EngineState::Ready {
                core_revision,
                event_sequence,
            } => {
                assert_eq!(core_revision.get(), 0);
                assert!(event_sequence.get() > first_sequence);
            }
            EngineState::AwaitingWorkspaceSelection
            | EngineState::Opening { .. }
            | EngineState::ReadOnlyRecovery { .. }
            | EngineState::ShuttingDown => {
                panic!(
                    "reopened direct workspace must be ready, got {:?}",
                    reopened.state()
                )
            }
        }
        assert_ne!(
            fs::read(journal_path).must_succeed("republished journal"),
            committed
        );
    }

    #[test]
    fn corrupt_journal_fails_closed_without_replacement() {
        for corrupt in [
            b"{".as_slice(),
            br#"{"magic":"LOMO_ENGINE","schema":99,"payload":"{}","checksum":"bad"}"#,
            br#"{"magic":"LOMO_ENGINE","schema":1,"payload":"{}","checksum":"bad"}"#,
        ] {
            let fixture = Fixture::new();
            let journal_path = fixture.config.journal_path().must_succeed("journal path");
            drop(LomoEngine::open(fixture.config.clone()).must_succeed("seed journal"));
            fs::write(&journal_path, corrupt).must_succeed("inject corrupt journal");

            let error = LomoEngine::open(fixture.config).must_fail("corruption must fail closed");
            assert_eq!(error.category(), ErrorCategory::Corruption);
            assert_eq!(
                fs::read(journal_path).must_succeed("corrupt journal retained"),
                corrupt
            );
        }
    }

    fn write_older_journal(
        journal_path: &std::path::Path,
        schema: u32,
        update: impl FnOnce(&mut serde_json::Value),
    ) {
        let mut envelope: serde_json::Value =
            serde_json::from_slice(&fs::read(journal_path).must_succeed("seeded journal"))
                .must_succeed("seeded envelope");
        let payload_text = envelope
            .get("payload")
            .must_succeed("payload field")
            .as_str()
            .must_succeed("payload text");
        let mut payload: serde_json::Value =
            serde_json::from_str(payload_text).must_succeed("payload JSON");
        update(&mut payload);
        let legacy_payload = serde_json::to_string(&payload).must_succeed("legacy payload");
        envelope
            .as_object_mut()
            .must_succeed("legacy envelope object")
            .extend([
                ("schema".to_owned(), serde_json::json!(schema)),
                (
                    "payload".to_owned(),
                    serde_json::Value::String(legacy_payload.clone()),
                ),
                (
                    "checksum".to_owned(),
                    serde_json::Value::String(lomo_core::hex_encode(&Sha256::digest(
                        legacy_payload.as_bytes(),
                    ))),
                ),
            ]);
        fs::write(
            journal_path,
            serde_json::to_vec(&envelope).must_succeed("legacy envelope"),
        )
        .must_succeed("install recorded journal");
    }

    #[test]
    fn a_previous_hosts_unfinished_task_neither_blocks_open_nor_acknowledges_an_old_dispatch() {
        let fixture = Fixture::new();
        let path = fixture.config.journal_path().must_succeed("journal");
        drop(LomoEngine::open(fixture.config.clone()).must_succeed("seed"));
        write_older_journal(&path, 4, |payload| {
            // A host task recorded by the v4 writer, alongside the actual completed bootstrap.
            *payload.pointer_mut("/next_id").must_succeed("next job") = serde_json::json!(20);
            payload.pointer_mut("/jobs").and_then(serde_json::Value::as_array_mut)
                .must_succeed("job table").push(serde_json::json!({
                    "job_id": "job-17",
                    "operation_id": "operation-17",
                    "deadline_epoch_millis": 4_102_444_800_000_u64,
                    "batch": {
                        "schema_version": 1, "job_id": "job-17", "batch_id": "batch-19",
                        "attempt": 1, "deadline_epoch_millis": 4_102_444_800_000_u64,
                        "actions": [{"Stat": {"action_id": "action-native-job-17",
                            "capability": "notes-root", "target": "Root"}}]
                    },
                    "status": "RunningNative", "driver_kind": "native-task",
                    "request_identity": "Unique", "is_bootstrap": false,
                    "pending_effect": {"native_task": {
                        "task_kind": "worker", "request_json": "{}", "attempt": 1, "dispatch_generation": 18
                    }}
                }));
        });
        let legacy = lomo_core::JobId::parse("job-17").must_succeed("old job");
        let engine = LomoEngine::open(fixture.config.clone()).must_succeed("reopen old journal");
        assert!(matches!(engine.state(), EngineState::Ready { .. }));
        assert!(matches!(
            engine.poll_job(&legacy).must_succeed("read old task"),
            JobStep::RunningNative {
                attempt: 2,
                dispatch_generation: 0,
                ..
            }
        ));
        assert_eq!(
            engine.cancel_job(&legacy).must_succeed("cancel old task"),
            lomo_core::CancelOutcome::Accepted
        );
        drop(engine);
        let engine = LomoEngine::open(fixture.config).must_succeed("reopen after cancellation");
        assert!(
            matches!(engine.poll_job(&legacy).must_succeed("check cancellation"),
            JobStep::Failed { error } if error.category() == ErrorCategory::Cancelled)
        );
    }

    #[test]
    fn schema_v2_read_action_without_locator_migrates_and_republishes_current_schema() {
        let fixture = Fixture::new();
        let journal_path = fixture.config.journal_path().must_succeed("journal path");
        drop(LomoEngine::open(fixture.config.clone()).must_succeed("seed journal"));

        write_older_journal(&journal_path, 2, |payload| {
            *payload
                .pointer_mut("/jobs/0/batch/actions")
                .must_succeed("legacy actions") = serde_json::json!([
                {
                    "ReadToExchange": {
                        "action_id": "action-legacy-read",
                        "capability": "direct-root",
                        "path": "2026-08-06.md",
                        "exchange_token": "ex.0123456789abcdef0123456789abcdef.legacy",
                        "expected_source": "Absent"
                    }
                }
            ]);
            *payload
                .pointer_mut("/jobs/0/driver_state_json")
                .must_succeed("legacy driver state") =
                serde_json::Value::String("legacy scan continuation".repeat(1024));
        });

        drop(LomoEngine::open(fixture.config).must_succeed("migrate schema-v2 journal"));

        let migrated_envelope: serde_json::Value =
            serde_json::from_slice(&fs::read(journal_path).must_succeed("migrated journal"))
                .must_succeed("migrated envelope");
        assert_eq!(
            migrated_envelope
                .get("schema")
                .must_succeed("migrated schema"),
            &serde_json::json!(4)
        );
        let migrated_payload: serde_json::Value = serde_json::from_str(
            migrated_envelope
                .get("payload")
                .must_succeed("migrated payload field")
                .as_str()
                .must_succeed("migrated payload text"),
        )
        .must_succeed("migrated payload");
        assert_eq!(
            migrated_payload
                .pointer("/jobs/0/batch/actions/0/ReadToExchange/locator")
                .must_succeed("migrated locator"),
            &serde_json::json!({"Path": "2026-08-06.md"})
        );
        assert_eq!(
            migrated_payload
                .pointer("/jobs/0/driver_state_json")
                .must_succeed("compacted driver state"),
            &serde_json::Value::Null
        );
    }
}
