#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed on missing storage facts"
)]
mod tests {
    use crate::support::{indexed_store, seed_memo};
    use lomo_store::{open_store, query_sidebar_projection};
    use tempfile::tempdir;

    #[test]
    fn reconciliation_evidence_expires_on_local_and_external_commits() {
        let root = tempdir().expect("root");
        seed_memo(root.path(), "one", "first", &[]);
        let store = indexed_store(root.path());
        let mut control = lomo_store::ControlStore::open(root.path()).expect("control");
        let first = store.reconciled_live_result().expect("digest");
        assert_eq!(store.reconciled_live_result().expect("repeat"), first);
        assert!(!store.control_state_diverged(&control).expect("initial"));
        control
            .set_pin_state("one", Some(12), "op-pin", 12)
            .expect("pin");
        assert!(store.control_state_diverged(&control).expect("new pin"));
        control
            .set_pin_state("one", None, "op-unpin", 13)
            .expect("clear");
        assert!(!store.control_state_diverged(&control).expect("clear pin"));
        let mut writer = lomo_store::ControlStore::open(root.path()).expect("second control");
        writer.record_purged_memo("one", 14, None).expect("purge");
        assert!(
            store
                .control_state_diverged(&control)
                .expect("external purge")
        );
        let other = open_store(root.path()).expect("second projection");
        other
            .connection
            .execute("DELETE FROM memo", [])
            .expect("external edit");
        let empty = store.reconciled_live_result().expect("updated digest");
        assert_eq!(empty.high_water_revision, first.high_water_revision);
        assert_eq!(empty.memos_indexed, 0);
        assert_ne!(empty.store_digest, first.store_digest);
    }

    #[test]
    fn startup_and_reminder_queries_seek_only_their_indexed_partitions() {
        let root = tempdir().expect("temporary root");
        let opened = open_store(root.path()).expect("open store");
        for (sql, index) in [
            (
                "SELECT rowid FROM memo WHERE pending_operation_id IS NOT NULL",
                "idx_memo_pending_operation",
            ),
            (
                "SELECT memo_id,reminders_json FROM memo INDEXED BY idx_memo_reminders WHERE is_trashed=0 AND pending_operation_id IS NULL AND reminders_json!='[]'",
                "idx_memo_reminders",
            ),
            (
                "SELECT EXISTS(SELECT 1 FROM memo INDEXED BY idx_memo_empty_time_part WHERE time_part = '')",
                "idx_memo_empty_time_part",
            ),
        ] {
            let mut statement = opened
                .connection
                .prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
                .expect("query plan");
            let plan = statement
                .query_map([], |row| row.get::<_, String>(3))
                .expect("explain")
                .map(|row| row.expect("plan row"))
                .collect::<Vec<_>>()
                .join("\n");
            assert!(plan.contains(index), "query must use {index}: {plan}");
            assert!(
                !plan.lines().any(|line| line == "SCAN memo"),
                "query must not scan the memo table: {plan}"
            );
        }
    }

    #[test]
    fn row_changes_and_rollbacks_keep_aggregate_counts_exact() {
        let root = tempdir().expect("temporary root");
        seed_memo(root.path(), "one", "hello #tag", &["tag"]);
        drop(indexed_store(root.path()));
        let opened = open_store(root.path()).expect("open store");
        let connection = &opened.connection;
        connection
            .execute_batch("BEGIN; UPDATE memo SET is_pinned=1, is_trashed=1;")
            .expect("change lifecycle");
        let counts: (i64, i64) = connection.query_row(
            "SELECT (SELECT value_i64 FROM stats WHERE key='pinned_count'), (SELECT value_i64 FROM stats WHERE key='trashed_count')", [],
            |row| Ok((row.get(0)?, row.get(1)?))).expect("aggregate counts");
        assert_eq!(counts, (1, 1));
        connection
            .execute_batch("ROLLBACK; DELETE FROM memo; DELETE FROM tag;")
            .expect("rollback and delete");
        let total: i64 = connection
            .query_row("SELECT SUM(value_i64) FROM stats", [], |row| row.get(0))
            .expect("read aggregate sum");
        assert_eq!(total, 0);
    }

    #[test]
    fn sidebar_tracks_tag_and_date_membership_through_trash_restore_and_cascade() {
        let root = tempdir().expect("temporary root");
        seed_memo(root.path(), "one", "hello #tag", &["tag"]);
        drop(indexed_store(root.path()));
        let opened = open_store(root.path()).expect("open store");
        let conn = &opened.connection;
        let initial = query_sidebar_projection(conn).expect("sidebar");
        assert_eq!(initial.tag_counts.len(), 1);
        assert_eq!(initial.date_counts.len(), 1);
        conn.execute_batch("BEGIN; UPDATE memo SET is_trashed=1;")
            .expect("trash");
        let trashed = query_sidebar_projection(conn).expect("trashed sidebar");
        assert!(trashed.date_counts.is_empty() && trashed.tag_counts.is_empty());
        conn.execute_batch("ROLLBACK;").expect("restore");
        assert_eq!(
            query_sidebar_projection(conn).expect("restored sidebar"),
            initial
        );
        conn.execute_batch("DELETE FROM memo;").expect("delete");
        let deleted = query_sidebar_projection(conn).expect("deleted sidebar");
        assert!(deleted.date_counts.is_empty() && deleted.tag_counts.is_empty());
    }
    #[test]
    fn one_utc_hour_can_split_into_two_local_hours() {
        let root = tempdir().expect("temporary root");
        seed_memo(root.path(), "early", "one", &[]);
        seed_memo(root.path(), "late", "two", &[]);
        drop(indexed_store(root.path()));
        let conn = open_store(root.path()).expect("writer").connection;
        let early = 1_767_226_500_000_i64;
        let late = early + 1_800_000;
        for (id, instant) in [("early", early), ("late", late)] {
            conn.execute(
                "UPDATE memo SET created_at_ms=?1 WHERE memo_id=?2",
                rusqlite::params![instant, id],
            )
            .expect("align time bucket");
        }
        let reader = lomo_store::StoreReader::open(root.path()).expect("reader");
        let mut counts = Vec::new();
        for zone_name in ["UTC", "Asia/Kolkata"] {
            let zone = jiff::tz::TimeZone::get(zone_name).expect("zone");
            let mut buckets = Vec::new();
            reader
                .visit_statistics(&zone, None, |bucket| {
                    buckets.push((bucket.first_ms, bucket.memo_count));
                    Ok(())
                })
                .expect("statistics time buckets");
            buckets.sort_unstable();
            counts.push(buckets);
        }
        assert_eq!(counts, [vec![(early, 2)], vec![(early, 1), (late, 1)]]);
    }

    #[test]
    fn historical_buckets_outside_exact_range_skip_subhour_memo_seeks() {
        let root = tempdir().expect("temporary root");
        seed_memo(root.path(), "old", "historical", &[]);
        drop(indexed_store(root.path()));
        let conn = open_store(root.path()).expect("writer").connection;
        let ts = 1_577_837_700_000_i64; // 2020-01-01T00:15:00Z
        let hour_start = ts - (ts % 3_600_000);
        conn.execute(
            "UPDATE memo SET created_at_ms=?1 WHERE memo_id='old'",
            rusqlite::params![ts],
        )
        .expect("set historical timestamp");
        let reader = lomo_store::StoreReader::open(root.path()).expect("reader");
        let utc = jiff::tz::TimeZone::UTC;
        let future_range = (1_767_225_600_000_i64, 1_798_761_600_000_i64);
        let mut buckets = Vec::new();
        reader
            .visit_statistics(&utc, Some(future_range), |bucket| {
                buckets.push((bucket.first_ms, bucket.last_ms, bucket.memo_count));
                Ok(())
            })
            .expect("historical fast-path buckets");
        assert_eq!(buckets, vec![(hour_start, hour_start + 3_599_999, 1)]);
    }
}
