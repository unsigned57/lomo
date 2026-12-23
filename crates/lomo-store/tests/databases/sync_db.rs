#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use std::fmt::Write as _;

    use lomo_core::ErrorCategory;
    use lomo_store::{
        SYNC_DB_FILE_NAME, SyncBaselineRecord, SyncPartitionState, SyncRemoteSeenSession,
        SyncStateStore, SyncTombstoneRecord,
    };
    use rusqlite::Connection;
    use tempfile::TempDir;

    fn large_baseline() -> Vec<SyncBaselineRecord> {
        let mut total_json_bytes = 0_usize;
        let baseline_records: Vec<SyncBaselineRecord> = (0..10_500_usize)
            .map(|i| {
                let path = format!("memos/partition-{:02}/doc-{i:06}.md", i % 16);
                let digest = format!("{i:064x}");
                let etag = format!("etag-{i:06}");
                let raw =
                    format!(r#"{{"path":"{path}","digest":"{digest}","remote_token":"{etag}"}}"#);
                total_json_bytes += raw.len();
                SyncBaselineRecord {
                    path,
                    partition_key: format!("partition-{:02}", i % 16),
                    content_digest: digest,
                    size_bytes: u64::try_from(128 + (i % 4096)).expect("size"),
                    mtime_ms: 1_750_000_000_000_i64 + i64::try_from(i).expect("i64"),
                    remote_etag: Some(etag),
                    updated_at_ms: 1_750_000_001_000_i64 + i64::try_from(i).expect("i64"),
                    raw_entry_json: raw,
                }
            })
            .collect();
        assert!(
            total_json_bytes > 1_500_000,
            "fixture must exceed legacy 1 MiB JSON cliff, got {total_json_bytes}"
        );
        baseline_records
    }

    #[test]
    fn sync_db_handles_large_baseline_and_tombstones_over_json_cliff() {
        let dir = TempDir::new().expect("tempdir");
        let mut store = SyncStateStore::open(dir.path()).expect("open sync.db");
        assert_eq!(store.path(), dir.path().join(SYNC_DB_FILE_NAME));
        assert!(!store.has_baseline_state().expect("initial baseline"));
        assert!(!store.has_tombstone_state().expect("initial tombstone"));

        let baseline_records = large_baseline();
        let tombstones: Vec<SyncTombstoneRecord> = (0..1_500_usize)
            .map(|i| {
                let path = format!("trash/doc-{i:05}.md");
                let digest = format!("{i:064x}");
                let raw = format!(
                    r#"{{"path":"{path}","remote_dataset_id":"ds-main","content_digest":"{digest}"}}"#
                );
                SyncTombstoneRecord {
                    path,
                    deleted_at_ms: 1_750_100_000_000_i64 + i64::try_from(i).expect("i64"),
                    last_digest: Some(digest),
                    raw_entry_json: raw,
                }
            })
            .collect();

        store
            .replace_baseline_with_meta(
                "baseline_meta",
                r#"{"schema":1,"fence":null}"#,
                &baseline_records,
            )
            .expect("write baseline");
        store
            .replace_tombstones_with_meta("tombstone_meta", r#"{"schema":1}"#, &tombstones)
            .expect("write tombstones");
        drop(store);

        let mut reopened = SyncStateStore::open(dir.path()).expect("reopen sync.db");
        assert!(reopened.has_baseline_state().expect("has baseline"));
        assert!(reopened.has_tombstone_state().expect("has tombstone"));
        assert_eq!(
            reopened
                .read_meta("baseline_meta")
                .expect("read meta")
                .as_deref(),
            Some(r#"{"schema":1,"fence":null}"#)
        );

        let mut visited = 0;
        let stopped = reopened
            .visit_baseline(Some("memos/partition-05/"), |row| {
                visited += 1;
                assert!(row.path.starts_with("memos/partition-05/"));
                Err(lomo_core::LomoError::from_platform_boundary(
                    ErrorCategory::Cancelled,
                    "cancelled",
                    lomo_core::RetryDisposition::Never,
                    None,
                    None,
                    "cancel listing",
                )?)
            })
            .expect_err("visitor cancellation");
        assert_eq!(stopped.code(), "cancelled");
        assert_eq!(visited, 1);
        let mut loaded_baseline = Vec::new();
        reopened
            .visit_baseline(None, |row| {
                loaded_baseline.push(row);
                Ok(())
            })
            .expect("load baseline");
        assert_eq!(loaded_baseline.len(), 10_500);
        let sample = loaded_baseline
            .iter()
            .find(|r| r.path == "memos/partition-05/doc-004005.md")
            .expect("sample baseline row");
        assert_eq!(sample.remote_etag.as_deref(), Some("etag-004005"));
        assert_eq!(sample.size_bytes, 128 + 4005);

        let mut loaded_tombstones = Vec::new();
        reopened
            .visit_tombstones(None, |row| {
                loaded_tombstones.push(row);
                Ok(())
            })
            .expect("load tombstones");
        assert_eq!(loaded_tombstones.len(), 1_500);
        assert_eq!(
            loaded_tombstones.first().map(|r| r.path.as_str()),
            Some("trash/doc-00000.md")
        );

        reopened.replace_baseline(&[]).expect("clear baseline rows");
        assert_eq!(reopened.count_baseline().expect("empty baseline"), 0);
        assert!(
            reopened
                .has_baseline_state()
                .expect("initialized metadata persists across empty baseline")
        );
    }

    #[test]
    fn sync_partition_state_round_trips_and_orders_deterministically() {
        let dir = TempDir::new().expect("tempdir");
        let mut store = SyncStateStore::open(dir.path()).expect("open sync.db");

        assert!(
            store
                .get_partition_state("2026-09")
                .expect("query missing")
                .is_none()
        );

        let p_b = SyncPartitionState {
            partition_key: "2026-09".to_owned(),
            last_remote_audit_ms: 1_750_000_000_000,
            dirty_flag: true,
            remote_count: 42,
        };
        let p_a = SyncPartitionState {
            partition_key: "2026-08".to_owned(),
            last_remote_audit_ms: 1_749_000_000_000,
            dirty_flag: false,
            remote_count: 10,
        };
        store.upsert_partition_state(&p_b).expect("upsert b");
        store.upsert_partition_state(&p_a).expect("upsert a");

        let updated_b = SyncPartitionState {
            dirty_flag: false,
            remote_count: 43,
            ..p_b
        };
        store.upsert_partition_state(&updated_b).expect("update b");

        assert_eq!(
            store.get_partition_state("2026-09").expect("get b"),
            Some(updated_b.clone())
        );
        assert_eq!(
            store.list_partition_states().expect("list"),
            vec![p_a, updated_b]
        );
    }

    #[test]
    fn sync_remote_seen_session_handles_over_100k_keys_and_rejects_duplicates() {
        let mut seen = SyncRemoteSeenSession::open().expect("open seen session");
        let mut path = String::with_capacity(32);
        for idx in 0..120_000_usize {
            path.clear();
            write!(path, "notes/d-{idx:06}.md").expect("format key");
            assert!(seen.record_seen(&path).expect("insert distinct path"));
        }

        assert_eq!(seen.count().expect("count"), 120_000);
        assert!(seen.contains("notes/d-119999.md").expect("contains tail"));
        assert!(!seen.contains("notes/missing.md").expect("missing absent"));
        assert!(
            !seen
                .record_seen("notes/d-042000.md")
                .expect("duplicate detected")
        );
        assert_eq!(seen.count().expect("count unchanged"), 120_000);

        let empty_err = seen
            .record_seen("")
            .expect_err("empty key must fail closed");
        assert_eq!(empty_err.category(), ErrorCategory::Validation);
    }

    #[test]
    fn sync_db_rejects_future_schema_version() {
        let dir = TempDir::new().expect("tempdir");
        let store = SyncStateStore::open(dir.path()).expect("seed");
        let db_path = store.path().to_path_buf();
        drop(store);

        let conn = Connection::open(&db_path).expect("raw sqlite");
        conn.pragma_update(None, "user_version", 999_u32)
            .expect("bump schema version");
        drop(conn);

        let err = SyncStateStore::open(dir.path()).expect_err("future schema must fail closed");
        assert_eq!(err.category(), ErrorCategory::Corruption);
        assert_eq!(err.code(), "unknown_schema_version");
    }

    #[test]
    fn sync_db_applies_baseline_and_tombstone_deltas_without_rewriting_untouched_rows() {
        let dir = TempDir::new().expect("tempdir");
        let mut store = SyncStateStore::open(dir.path()).expect("open sync.db");

        let baseline_records: Vec<SyncBaselineRecord> = (0..10_000_usize)
            .map(|i| SyncBaselineRecord {
                path: format!("memos/p-{:02}/doc-{i:05}.md", i % 8),
                partition_key: format!("p-{:02}", i % 8),
                content_digest: format!("{i:064x}"),
                size_bytes: 256,
                mtime_ms: 1_750_000_000_000,
                remote_etag: Some(format!("etag-{i:05}")),
                updated_at_ms: 1_750_000_000_000,
                raw_entry_json: format!(
                    r#"{{"path":"memos/p-{:02}/doc-{i:05}.md","digest":"{i:064x}","remote_token":"etag-{i:05}"}}"#,
                    i % 8
                ),
            })
            .collect();
        let tombstones: Vec<SyncTombstoneRecord> = (0..1_500_usize)
            .map(|i| SyncTombstoneRecord {
                path: format!("trash/doc-{i:05}.md"),
                deleted_at_ms: 1_750_100_000_000,
                last_digest: Some(format!("{i:064x}")),
                raw_entry_json: format!(
                    r#"{{"path":"trash/doc-{i:05}.md","remote_dataset_id":"ds-main","content_digest":"{i:064x}"}}"#
                ),
            })
            .collect();

        store
            .replace_baseline_with_meta(
                "baseline_meta",
                r#"{"schema":1,"fence":null}"#,
                &baseline_records,
            )
            .expect("seed baseline");
        store
            .replace_tombstones_with_meta("tombstone_meta", r#"{"schema":1}"#, &tombstones)
            .expect("seed tombstones");

        let baseline_changes_before = store.total_changes();
        let added = SyncBaselineRecord {
            path: "memos/p-00/doc-10000.md".to_owned(),
            partition_key: "p-00".to_owned(),
            content_digest: "f".repeat(64),
            size_bytes: 512,
            mtime_ms: 1_750_000_001_000,
            remote_etag: Some("etag-10000".to_owned()),
            updated_at_ms: 1_750_000_001_000,
            raw_entry_json: format!(
                r#"{{"path":"memos/p-00/doc-10000.md","digest":"{}","remote_token":"etag-10000"}}"#,
                "f".repeat(64)
            ),
        };
        store
            .apply_baseline_delta(
                Some(("baseline_meta", r#"{"schema":1,"fence":null}"#)),
                &[added],
                &["memos/p-00/doc-00000.md"],
            )
            .expect("apply baseline delta");
        let baseline_changes_delta = store.total_changes() - baseline_changes_before;
        assert!(
            baseline_changes_delta <= 3,
            "incremental baseline delta must not rewrite 10k rows; SQLite touched {baseline_changes_delta} rows"
        );
        assert_eq!(store.count_baseline().expect("count"), 10_000);

        let tombstone_changes_before = store.total_changes();
        let extra_tombstone = SyncTombstoneRecord {
            path: "trash/doc-01500.md".to_owned(),
            deleted_at_ms: 1_750_200_000_000,
            last_digest: Some("e".repeat(64)),
            raw_entry_json: format!(
                r#"{{"path":"trash/doc-01500.md","remote_dataset_id":"ds-main","content_digest":"{}"}}"#,
                "e".repeat(64)
            ),
        };
        store
            .upsert_tombstones_with_meta("tombstone_meta", r#"{"schema":1}"#, &[extra_tombstone])
            .expect("upsert tombstone");
        let tombstone_changes_delta = store.total_changes() - tombstone_changes_before;
        assert!(
            tombstone_changes_delta <= 2,
            "incremental tombstone upsert must not rewrite 1.5k rows; SQLite touched {tombstone_changes_delta} rows"
        );
        let mut count = 0;
        store
            .visit_tombstones(Some("trash/"), |_| {
                count += 1;
                Ok(())
            })
            .expect("tombstones");
        assert_eq!(count, 1_501);
    }
}
