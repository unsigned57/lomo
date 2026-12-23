#[cfg(test)]
#[expect(
    clippy::expect_used,
    clippy::indexing_slicing,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use crate::support::TestWorkspace;
    use std::{time::Duration, time::Instant};

    use lomo_application::{CreateMemoRequest, UpdateMemoRequest};
    use lomo_core::{OperationId, RelativeWorkspacePath};
    use lomo_store::ControlStore;
    use lomo_workspace::{MemoIdentityMap, WorkspaceRootId};

    /// Retained durable witness window per document, pinned by the workspace contract.
    const WITNESS_BUDGET: usize = 64;
    /// Upper bound for the serialized identity record under the witness window.
    const RECORD_BYTE_BUDGET: usize = WITNESS_BUDGET * 512;
    /// Measured commits after the witness window has reached its retained capacity.
    const COMMITS: usize = 140;
    /// Compare saturated witness windows with the existing 1.75x latency budget.
    const MAX_LATENCY_RATIO_NUM: u128 = 7;
    const MAX_LATENCY_RATIO_DEN: u128 = 4;

    fn setup_test_context() -> TestWorkspace {
        TestWorkspace::open("test-notes-root").expect("open direct workspace")
    }

    fn seed_document(ctx: &TestWorkspace) -> lomo_application::MemoVersion {
        let created = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse("op-witness-seed").expect("valid op"),
                relative_path: Some(
                    RelativeWorkspacePath::parse("2026_10_01.md").expect("valid path"),
                ),
                time_token: Some("10:00:00".to_owned()),
                content: format!("witness seed {}", "x".repeat(300)),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("seed memo");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        lomo_application::MemoVersion::try_from(&created.commit_result).expect("version")
    }

    /// One fixed-size `update_memo` commit; returns wall-clock latency and the new
    /// document fingerprint for the next revision.
    fn commit_update(
        ctx: &TestWorkspace,
        index: usize,
        version: &lomo_application::MemoVersion,
    ) -> (Duration, lomo_application::MemoVersion) {
        let started = Instant::now();
        let result = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse(&format!("op-witness-{index:04}"))
                    .expect("valid op"),
                version: version.clone(),
                // Fixed-size body keeps the document itself constant: any measured
                // drift belongs to journal growth, not content growth.
                content: format!("{} revision {index:06}", "x".repeat(280)),
                pending_promotes: Vec::new(),
            })
            .expect("update memo");
        ctx.session
            .settle_workspace()
            .expect("committed writes converge");
        (
            started.elapsed(),
            lomo_application::MemoVersion::try_from(&result.commit_result).expect("version"),
        )
    }

    fn identity_record(ctx: &TestWorkspace) -> Vec<u8> {
        let control = ControlStore::open(&ctx.config.state_dir).expect("open control store");
        let map = control
            .get_identity_map_for_path(WorkspaceRootId::Notes, "2026_10_01.md")
            .expect("query identity map")
            .expect("identity map");
        map.encode().expect("encode identity map")
    }

    fn median(durations: &[Duration]) -> Duration {
        let mut sorted = durations.to_vec();
        sorted.sort();
        sorted[sorted.len() / 2]
    }

    #[test]
    fn commit_work_is_bounded_as_document_history_grows() {
        let ctx = setup_test_context();
        let mut version = seed_document(&ctx);
        for index in 0..WITNESS_BUDGET {
            let (_, next) = commit_update(&ctx, index, &version);
            version = next;
        }
        let baseline_record = identity_record(&ctx);
        let baseline_map = MemoIdentityMap::decode(&baseline_record).expect("decode baseline");
        assert_eq!(
            baseline_map.operations().len(),
            WITNESS_BUDGET,
            "latency sampling requires a saturated witness tail"
        );
        let mut durations = Vec::with_capacity(COMMITS);
        for index in WITNESS_BUDGET..WITNESS_BUDGET + COMMITS {
            let (elapsed, next) = commit_update(&ctx, index, &version);
            durations.push(elapsed);
            version = next;
        }

        let record = identity_record(&ctx);
        let map = MemoIdentityMap::decode(&record).expect("decode identity record");
        assert!(
            map.operations().len() <= WITNESS_BUDGET,
            "durable identity journal must stay a bounded witness tail, found {} operations",
            map.operations().len()
        );
        assert!(
            record.len() <= RECORD_BYTE_BUDGET,
            "identity record grew to {} bytes after {} commits",
            record.len(),
            WITNESS_BUDGET + COMMITS
        );

        let head = median(&durations[..30]);
        let tail = median(&durations[COMMITS - 30..]);
        assert!(
            tail.as_micros() * MAX_LATENCY_RATIO_DEN <= head.as_micros() * MAX_LATENCY_RATIO_NUM,
            "per-commit latency grew with history depth: first-stretch median {head:?}, last-stretch median {tail:?}"
        );
    }

    #[test]
    fn operation_evicted_from_every_witness_window_still_expires() {
        let ctx = setup_test_context();
        let mut version = seed_document(&ctx);
        for index in 0..WITNESS_BUDGET + 8 {
            let (_, next) = commit_update(&ctx, index, &version);
            version = next;
        }
        // Retire three epochs: the first operation's receipt leaves the committed
        // directory and its id leaves the two retained retired-epoch witnesses.
        for round in 0..3 {
            assert!(
                ctx.session.seal().expect("seal epoch"),
                "epoch {round} must retire with an empty pending set"
            );
        }
        // `op-witness-0000` is now evicted from the intent journal's retired window
        // and from the identity record's retained tail; the committed-operation
        // index in the projection is the only remaining durable witness.
        let error = ctx
            .session
            .update_memo(UpdateMemoRequest {
                operation_id: OperationId::parse("op-witness-0000").expect("valid op"),
                version: version.clone(),
                content: format!("{} revision {:06}", "x".repeat(280), 0),
                pending_promotes: Vec::new(),
            })
            .expect_err("an operation evicted from every witness must expire");
        assert_eq!(error.code(), "operation_expired");

        // The witness check did not poison the session: a fresh operation commits.
        let (_, _) = commit_update(&ctx, WITNESS_BUDGET + 100, &version);
    }
}
