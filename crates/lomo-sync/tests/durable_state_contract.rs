// Dependency upgrade — Test Change Justification:
// Reason category: mechanical migration.
// Old behavior/assertion being replaced: old dependency API spelling and boolean empty checks.
// Why old assertion is no longer correct: updated APIs and Rust 1.99 diagnostics require explicit
// byte encoding, image geometry types and equality assertions that print failing collections.
// Coverage preserved by: the same scenarios, input bytes, expected values, ordering and failures.
// Why this is not fitting the test to the implementation: observable behavior and golden vectors
// are unchanged; only equivalent API/assertion syntax and fixture construction are migrated.
//
//! Behavior Contract (P5-03 durable session/baseline/tombstone)
//!
//! Capability: durable `.lomo/sync/v1` records use schema/checksum/size limits; corrupt bytes
//! return `CorruptState` (corruption category) without clean slate; identity fence mismatches
//! reject.
//!
//! Scenarios:
//! - Given a session, when written and read, then fence and kind round-trip.
//! - Given corrupt magic or checksum, when decode runs, then corruption codes fire and bytes stay.
//! - Given oversized payload, when encode runs, then resource-limit fails.
//! - Given mismatched generation fence, when `matches` runs, then validation rejects (no clean slate).
//! - Given the workspace cycle lock path, when two exclusive acquires run, then the second fails
//!   `process_lock_held` without sleeping.
//! - Given a held cycle lock and a written session revision, when the second holder is refused,
//!   then the on-disk revision is unchanged; after release the next holder advances it.
//!
//! Observable outcomes: round-trip equality, error codes/categories, retained corrupt files,
//! exclusive cycle lock, preserved then advanced `session_revision`. Excludes: `SQLite` authority,
//! production DI, provider adapters.

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use std::fs;

    use lomo_core::ErrorCategory;
    use lomo_sync::{
        BaselineHead, SYNC_DURABLE_SCHEMA, SessionKind, SyncIdentityFence, SyncPaths, SyncSession,
        decode_sync_record, encode_sync_record, error_category, read_baseline, read_session,
        write_baseline, write_session,
    };
    use lomo_workspace::{RemoteDatasetId, RemoteIdentityDigest, WorkspaceGenerationId};
    use tempfile::tempdir;

    fn fence() -> SyncIdentityFence {
        let generation = WorkspaceGenerationId::parse(&"ab".repeat(32)).expect("gen");
        let dataset = RemoteDatasetId::parse("dataset-1").expect("dataset");
        let identity = RemoteIdentityDigest::parse(&"cd".repeat(32)).expect("identity");
        SyncIdentityFence::from_parts(&generation, &dataset, &identity)
    }

    #[test]
    fn session_round_trips_on_disk() {
        let temporary = tempdir().expect("temp");
        let paths = SyncPaths::for_control_root(temporary.path());
        let session =
            SyncSession::new(fence(), SessionKind::FirstTakeover, "session-1").expect("session");
        write_session(&paths, &session).expect("write");
        let loaded = read_session(&paths).expect("read");
        assert_eq!(loaded.schema, SYNC_DURABLE_SCHEMA);
        assert_eq!(loaded.kind, SessionKind::FirstTakeover);
        assert_eq!(loaded.session_id, "session-1");
        assert_eq!(loaded.fence, session.fence);
    }

    #[test]
    fn baseline_empty_when_missing_and_round_trips_when_present() {
        let temporary = tempdir().expect("temp");
        let paths = SyncPaths::for_control_root(temporary.path());
        let empty = read_baseline(&paths).expect("missing is empty");
        assert!(!empty.is_established());
        assert_eq!(empty.entries, Vec::<lomo_sync::BaselineEntry>::new());

        let mut head = BaselineHead::empty();
        head.fence = Some(fence());
        write_baseline(&paths, &head).expect("write");
        let loaded = read_baseline(&paths).expect("read");
        assert!(loaded.is_established());
        assert_eq!(loaded.fence, head.fence);
    }

    #[test]
    fn corrupt_magic_is_corrupt_state_not_clean_slate() {
        let temporary = tempdir().expect("temp");
        let paths = SyncPaths::for_control_root(temporary.path());
        paths.ensure_layout().expect("layout");
        let corrupt = b"BAD!\x01\x00\x00\x00";
        fs::write(&paths.session, corrupt).expect("seed corrupt");
        let err = read_session(&paths).expect_err("must fail");
        assert_eq!(error_category(&err), ErrorCategory::Corruption);
        assert!(
            err.code() == "sync_bad_magic"
                || err.code() == "sync_record_truncated"
                || err.code().starts_with("sync_"),
            "expected corrupt-state code, got {}",
            err.code()
        );
        // Bytes retained (no clean slate).
        assert_eq!(fs::read(&paths.session).expect("retained"), corrupt);
    }

    #[test]
    fn checksum_mismatch_is_corrupt_state() {
        let body = r#"{"schema":1}"#;
        let mut bytes = encode_sync_record(SYNC_DURABLE_SCHEMA, body).expect("encode");
        // Flip a payload byte after the checksum header.
        let last = bytes.len().checked_sub(1).expect("encoded bytes non-empty");
        let byte = bytes.get_mut(last).expect("last payload byte");
        *byte ^= 0xff;
        let err = decode_sync_record(&bytes).expect_err("checksum");
        assert_eq!(err.category(), ErrorCategory::Corruption);
        assert_eq!(err.code(), "sync_checksum_mismatch");
    }

    #[test]
    fn unknown_schema_is_corrupt_state() {
        let body = "{}";
        let bytes = encode_sync_record(99, body).expect("encode");
        let err = decode_sync_record(&bytes).expect_err("schema");
        assert_eq!(err.category(), ErrorCategory::Corruption);
        assert_eq!(err.code(), "sync_unknown_schema");
    }

    #[test]
    fn oversized_record_fails_resource_limit_on_encode() {
        let huge = "x".repeat(lomo_sync::MAX_DURABLE_RECORD_BYTES + 1);
        let err = encode_sync_record(SYNC_DURABLE_SCHEMA, &huge).expect_err("size");
        assert_eq!(err.category(), ErrorCategory::ResourceLimit);
        assert_eq!(err.code(), "sync_record_too_large");
    }

    #[test]
    fn identity_fence_mismatch_rejects_without_clean_slate() {
        let f = fence();
        let other_generation = WorkspaceGenerationId::parse(&"11".repeat(32)).expect("gen");
        let dataset = RemoteDatasetId::parse("dataset-1").expect("dataset");
        let identity = RemoteIdentityDigest::parse(&"cd".repeat(32)).expect("identity");
        let err = f
            .matches(&other_generation, &dataset, &identity)
            .expect_err("mismatch");
        assert_eq!(err.category(), ErrorCategory::Validation);
        assert_eq!(err.code(), "sync_identity_mismatch");
    }

    #[test]
    fn cycle_lock_path_is_exclusive_without_sleep() {
        let temporary = tempdir().expect("temp");
        let paths = SyncPaths::for_control_root(temporary.path());
        paths.ensure_layout().expect("layout");
        assert!(
            paths.cycle_lock.starts_with(&paths.root),
            "cycle lock must live under the sync control root"
        );

        let first = lomo_platform_fs::ProcessFileLock::try_acquire(&paths.cycle_lock)
            .expect("first holder");
        let mut session =
            SyncSession::new(fence(), SessionKind::Incremental, "rev-lock").expect("session");
        write_session(&paths, &session).expect("write revision 1");
        assert_eq!(read_session(&paths).expect("read held").session_revision, 1);

        let err = lomo_platform_fs::ProcessFileLock::try_acquire(&paths.cycle_lock)
            .expect_err("second holder");
        assert_eq!(err.category(), ErrorCategory::Conflict);
        assert_eq!(err.code(), "process_lock_held");
        assert_eq!(
            read_session(&paths)
                .expect("refused holder must not clobber")
                .session_revision,
            1,
            "exclusive refusal must leave the durable revision intact"
        );

        first.unlock().expect("unlock");
        let _released = lomo_platform_fs::ProcessFileLock::try_acquire(&paths.cycle_lock)
            .expect("after release");
        session.session_revision = 2;
        write_session(&paths, &session).expect("write revision 2");
        assert_eq!(
            read_session(&paths)
                .expect("read after serialize")
                .session_revision,
            2
        );
    }
}

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "sync.db contract tests fail closed with panics"
)]
mod sync_db_durable_tests {
    use std::fs;

    use lomo_core::ErrorCategory;
    use lomo_store::SyncStateStore;
    use lomo_sync::{
        BaselineHead, ContentDigest, MAX_DURABLE_RECORD_BYTES, SYNC_DURABLE_SCHEMA,
        SyncIdentityFence, SyncPath, SyncPaths, TombstoneEntry, TombstoneSet, read_baseline,
        read_tombstones, write_baseline, write_sync_record_atomic, write_tombstones,
    };
    use lomo_workspace::{RemoteDatasetId, RemoteIdentityDigest, WorkspaceGenerationId};
    use tempfile::tempdir;

    fn sample_fence() -> SyncIdentityFence {
        SyncIdentityFence::from_parts(
            &WorkspaceGenerationId::parse(&"11".repeat(32)).expect("gen"),
            &RemoteDatasetId::parse("ds-syncdb").expect("ds"),
            &RemoteIdentityDigest::parse(&"22".repeat(32)).expect("remote"),
        )
    }

    #[test]
    fn large_baseline_and_tombstones_exceeding_one_mib_persist_via_sync_db() {
        let dir = tempdir().expect("tempdir");
        let paths = SyncPaths::for_control_root(dir.path());

        let mut head = BaselineHead::empty();
        head.fence = Some(sample_fence());
        for i in 0..10_500_usize {
            let p = SyncPath::parse(&format!("memo/year-2026/entry-{i:06}.md")).expect("path");
            let d = ContentDigest::parse(&format!("{i:064x}")).expect("digest");
            head.upsert(&p, &d, format!("etag-{i:06}"));
        }
        assert!(
            serde_json::to_string(&head).expect("json").len() > MAX_DURABLE_RECORD_BYTES,
            "baseline fixture must exceed legacy 1 MiB JSON cliff"
        );

        let mut tombstones = TombstoneSet::empty();
        for i in 0..8_500_usize {
            tombstones.entries.push(TombstoneEntry {
                path: format!("memo/deleted/doc-{i:06}.md"),
                remote_dataset_id: "ds-syncdb".to_owned(),
                content_digest: format!("{i:064x}"),
            });
        }
        assert!(
            serde_json::to_string(&tombstones).expect("json").len() > MAX_DURABLE_RECORD_BYTES,
            "tombstones fixture must exceed legacy 1 MiB JSON cliff"
        );

        write_baseline(&paths, &head).expect("write large baseline to sync.db");
        write_tombstones(&paths, &tombstones).expect("write large tombstones to sync.db");
        assert!(paths.sync_db.exists());
        assert!(!paths.baseline.exists());
        assert!(!paths.tombstones.exists());

        let reopened = SyncPaths::for_control_root(dir.path());
        let loaded_head = read_baseline(&reopened).expect("read large baseline");
        assert_eq!(loaded_head.fence, head.fence);
        assert_eq!(loaded_head.entries.len(), 10_500);
        assert_eq!(
            loaded_head
                .get("memo/year-2026/entry-010499.md")
                .map(|e| e.remote_token.as_str()),
            Some("etag-010499")
        );

        let loaded_tombstones = read_tombstones(&reopened).expect("read large tombstones");
        assert_eq!(loaded_tombstones.entries.len(), 8_500);
        assert!(loaded_tombstones.contains_path("memo/deleted/doc-008499.md"));
    }

    #[test]
    fn legacy_rec_files_migrate_once_into_sync_db_and_corrupt_rec_fails_closed() {
        let dir = tempdir().expect("tempdir");
        let paths = SyncPaths::for_control_root(dir.path());
        paths.ensure_layout().expect("layout");

        let mut head = BaselineHead::empty();
        head.fence = Some(sample_fence());
        head.upsert(
            &SyncPath::parse("memo/legacy.md").expect("path"),
            &ContentDigest::parse(&"aa".repeat(32)).expect("digest"),
            "tok-legacy".to_owned(),
        );
        let mut tombstones = TombstoneSet::empty();
        tombstones.entries.push(TombstoneEntry {
            path: "memo/legacy-gone.md".to_owned(),
            remote_dataset_id: "ds-syncdb".to_owned(),
            content_digest: "bb".repeat(32),
        });

        write_sync_record_atomic(
            &paths.baseline,
            SYNC_DURABLE_SCHEMA,
            &serde_json::to_string(&head).expect("json"),
        )
        .expect("write legacy baseline.rec");
        write_sync_record_atomic(
            &paths.tombstones,
            SYNC_DURABLE_SCHEMA,
            &serde_json::to_string(&tombstones).expect("json"),
        )
        .expect("write legacy tombstones.rec");

        assert_eq!(
            read_baseline(&paths)
                .expect("migrate baseline")
                .entries
                .len(),
            1
        );
        assert_eq!(
            read_tombstones(&paths)
                .expect("migrate tombstones")
                .entries
                .len(),
            1
        );
        assert!(paths.sync_db.exists());

        fs::remove_file(&paths.baseline).expect("drop legacy baseline.rec");
        fs::remove_file(&paths.tombstones).expect("drop legacy tombstones.rec");
        assert_eq!(
            read_baseline(&paths)
                .expect("read from sync.db")
                .get("memo/legacy.md")
                .map(|e| e.remote_token.as_str()),
            Some("tok-legacy")
        );
        assert!(
            read_tombstones(&paths)
                .expect("read tombstones from sync.db")
                .contains_path("memo/legacy-gone.md")
        );

        let corrupt_dir = tempdir().expect("corrupt dir");
        let corrupt_paths = SyncPaths::for_control_root(corrupt_dir.path());
        corrupt_paths.ensure_layout().expect("layout");
        fs::write(&corrupt_paths.baseline, b"BADMAGIC").expect("corrupt legacy baseline.rec");
        let legacy_err =
            read_baseline(&corrupt_paths).expect_err("corrupt legacy rec must fail closed");
        assert_eq!(legacy_err.category(), ErrorCategory::Corruption);

        let mut store = SyncStateStore::open(&paths.root).expect("open sync.db");
        store
            .write_meta("baseline_meta", "{not-json")
            .expect("corrupt baseline meta");
        drop(store);
        let db_err = read_baseline(&paths).expect_err("corrupt sync.db meta must fail closed");
        assert_eq!(db_err.category(), ErrorCategory::Corruption);
        assert_eq!(db_err.code(), "baseline_payload_invalid");
    }
}
