#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use lomo_store::SnoozeStore;
    use tempfile::tempdir;

    #[test]
    fn expired_bindings_do_not_exhaust_the_durable_budget() {
        let dir = tempdir().expect("dir");
        let mut store = SnoozeStore::open_app_private(dir.path()).expect("open");
        for i in 0..1024_u32 {
            store
                .bind_until("gen", &format!("reminder-{i}"), 1)
                .expect("expired binding");
        }
        store
            .bind_until("gen", "fresh", i64::MAX / 4)
            .expect("reclaim expired entries");
        let reopened = SnoozeStore::open_app_private(dir.path()).expect("reopen");
        assert_eq!(reopened.snooze_until("gen", "fresh"), Some(i64::MAX / 4));
    }

    #[test]
    fn snoozes_stay_out_of_the_synced_workspace() {
        let dir = tempdir().expect("dir");
        let forbidden = dir.path().join(".lomo").join("state");
        let err = SnoozeStore::open_app_private(&forbidden).expect_err("workspace is not private");
        assert_eq!(err.code(), "snooze_in_lomo_forbidden");
        assert!(!forbidden.exists());
    }

    #[test]
    fn recover_app_private_quarantines_corrupt_payload() {
        let dir = tempdir().expect("dir");
        std::fs::create_dir_all(dir.path()).expect("mkdir");
        std::fs::write(dir.path().join("reminder_snooze.v1.json"), b"\xff\xfe").expect("write");
        let store = SnoozeStore::recover_app_private(dir.path()).expect("recover");
        assert!(!store.recovery_pending());
        let quarantined: Vec<_> = std::fs::read_dir(dir.path())
            .expect("read_dir")
            .collect::<Result<Vec<_>, _>>()
            .expect("entries")
            .into_iter()
            .filter(|e| e.file_name().to_string_lossy().contains(".corrupt-"))
            .collect();
        assert_eq!(quarantined.len(), 1);
    }
}
