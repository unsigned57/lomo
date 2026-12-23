#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "feasibility contract harness fails closed with panics on missing probe facts"
)]
mod tests {
    use std::time::{SystemTime, UNIX_EPOCH};

    use lomo_feasibility::run_sqlite_probe;

    #[test]
    fn bundled_sqlite_supports_wal_fk_fts5_backup_and_reopen() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .expect("time")
            .as_nanos();
        let path = std::env::temp_dir().join(format!("lomo-sqlite-probe-{nanos}.db"));
        let report = run_sqlite_probe(&path).expect("sqlite probe");
        assert!(report.foreign_keys);
        assert_eq!(report.journal_mode, "wal");
        assert_eq!(report.fts5_query_count, 1);
        assert!(report.integrity_ok);
        assert_eq!(report.backup_row_count, 1);
        drop(std::fs::remove_file(path.with_extension("backup.db")));
        drop(std::fs::remove_file(path));
    }
}
