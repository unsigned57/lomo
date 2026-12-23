#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed with panics on missing facts"
)]
mod tests {
    use jiff::tz::TimeZone;
    use lomo_store::{
        ReminderPlan, ReminderQuery, SnoozeStore, StoreReader, resolve_floating_local_to_utc_ms,
    };
    use tempfile::{TempDir, tempdir};

    fn new_york() -> TimeZone {
        TimeZone::get("America/New_York").expect("bundled tzdb")
    }

    fn lord_howe() -> TimeZone {
        TimeZone::get("Australia/Lord_Howe").expect("bundled tzdb")
    }

    struct Journal {
        reader: StoreReader,
        snooze: SnoozeStore,
        _root: TempDir,
    }

    impl Journal {
        fn new(body: &str) -> Self {
            let root = tempdir().expect("journal");
            crate::support::seed_memo(root.path(), "memo-1", body, &[]);
            drop(crate::support::indexed_store(root.path()));
            Self {
                reader: StoreReader::open(root.path()).expect("reader"),
                snooze: SnoozeStore::open_app_private(root.path().join("private"))
                    .expect("snooze state"),
                _root: root,
            }
        }

        fn query(time: &str, generation: &str, limit: usize) -> ReminderQuery {
            let zone = new_york();
            ReminderQuery {
                now_utc_ms: resolve_floating_local_to_utc_ms(time, &zone).expect("clock"),
                zone,
                workspace_generation: generation.to_owned(),
                rolling_window: limit,
            }
        }

        fn plan(&self, time: &str, generation: &str, limit: usize) -> ReminderPlan {
            self.reader
                .reminder_window(&Self::query(time, generation, limit), &self.snooze)
                .expect("plan")
                .1
                .plan
        }
    }

    #[test]
    fn invalid_and_leap_local_times_fail_closed_or_resolve() {
        let zone = new_york();
        for bad in [
            "not-a-date",
            "2024-13-01-09:00",
            "2024-02-30-09:00",
            "2024-04-31-09:00",
            "2024-01-01-24:00",
            "2024-01-01-12:60",
            "2024/01/01-09:00",
        ] {
            let err = resolve_floating_local_to_utc_ms(bad, &zone).expect_err(bad);
            assert_eq!(
                err.code(),
                "invalid_due_at_local",
                "bad={bad} code={}",
                err.code()
            );
        }
        // Leap day is valid.
        let leap = resolve_floating_local_to_utc_ms("2024-02-29-12:00", &zone).expect("leap");
        assert!(leap > 0);
        // Non-leap Feb 29 fails.
        let err =
            resolve_floating_local_to_utc_ms("2023-02-29-12:00", &zone).expect_err("non-leap");
        assert_eq!(err.code(), "invalid_due_at_local");
    }

    #[test]
    fn dst_gap_resolves_to_first_valid_instant() {
        let zone = new_york();
        let utc = resolve_floating_local_to_utc_ms("2024-03-10-02:30", &zone).expect("gap resolve");
        assert_eq!(utc, 1_710_054_000_000);
    }

    #[test]
    fn dst_gap_start_wall_time_clamps_to_transition() {
        let zone = new_york();
        // 02:00 is the first nonexistent local minute: the gap boundary itself must clamp
        // to the transition instant like every other interior wall time.
        let utc = resolve_floating_local_to_utc_ms("2024-03-10-02:00", &zone)
            .expect("gap start resolves to transition instant");
        assert_eq!(utc, 1_710_054_000_000);
    }

    #[test]
    fn dst_overlap_chooses_earlier_instant() {
        let zone = new_york();
        let utc =
            resolve_floating_local_to_utc_ms("2024-11-03-01:30", &zone).expect("overlap resolve");
        assert_eq!(utc, 1_730_611_800_000);
    }

    #[test]
    fn dst_gap_edges_straddle_the_transition() {
        let zone = new_york();
        // The last valid wall before the gap keeps the pre-gap offset (01:59 EST → 06:59Z).
        let before = resolve_floating_local_to_utc_ms("2024-03-10-01:59", &zone).expect("pre-gap");
        assert_eq!(before, 1_710_053_940_000);
        // The first valid wall after the gap is the transition instant itself (03:00 EDT →
        // 07:00Z) — the same instant every in-gap wall clamps to.
        let end = resolve_floating_local_to_utc_ms("2024-03-10-03:00", &zone).expect("gap end");
        assert_eq!(end, 1_710_054_000_000);
    }

    #[test]
    fn dst_fold_boundaries_choose_first_occurrence() {
        let zone = new_york();
        // Fold interval [01:00, 02:00) local repeats: both endpoints take the earlier (EDT,
        // UTC-4) occurrence; 02:00 is unambiguous standard time.
        let fold_start =
            resolve_floating_local_to_utc_ms("2024-11-03-01:00", &zone).expect("fold start");
        assert_eq!(fold_start, 1_730_610_000_000);
        let fold_last =
            resolve_floating_local_to_utc_ms("2024-11-03-01:59", &zone).expect("fold last");
        assert_eq!(fold_last, 1_730_613_540_000);
        let after_fold =
            resolve_floating_local_to_utc_ms("2024-11-03-02:00", &zone).expect("after fold");
        assert_eq!(after_fold, 1_730_617_200_000);
    }

    #[test]
    fn skipped_regime_phantom_fold_resolves_to_real_occurrence() {
        // America/Godthab adopted permanent UTC-02 in March 2023 — the spring step was
        // skipped — yet the tzif record pair for October still implies a {-01,-02} fold.
        // The earlier "occurrence" is phantom (its offset was never in force); the wall
        // resolves to the only instant that actually displays it.
        let zone = TimeZone::get("America/Godthab").expect("bundled tzdb");
        let utc = resolve_floating_local_to_utc_ms("2023-10-28-23:30", &zone)
            .expect("phantom fold resolves");
        assert_eq!(utc, 1_698_543_000_000);
    }

    #[test]
    fn non_hour_dst_gap_clamps_to_transition() {
        let zone = lord_howe();
        // Australia/Lord_Howe springs forward 30 minutes: local wall jumps 2024-10-06
        // 02:00 → 02:30, so the whole half-open interval [02:00, 02:30) is a gap.
        let gap_start =
            resolve_floating_local_to_utc_ms("2024-10-06-02:00", &zone).expect("gap start");
        assert_eq!(gap_start, 1_728_142_200_000);
        let interior =
            resolve_floating_local_to_utc_ms("2024-10-06-02:15", &zone).expect("gap interior");
        assert_eq!(interior, 1_728_142_200_000);
        let gap_end = resolve_floating_local_to_utc_ms("2024-10-06-02:30", &zone).expect("gap end");
        assert_eq!(gap_end, 1_728_142_200_000);
        let before = resolve_floating_local_to_utc_ms("2024-10-06-01:59", &zone).expect("pre-gap");
        assert_eq!(before, 1_728_142_140_000);
    }

    #[test]
    fn ordinary_local_time_resolves_with_active_offset() {
        let zone = new_york();
        let utc = resolve_floating_local_to_utc_ms("2024-07-01-12:00", &zone).expect("summer");
        assert_eq!(utc, 1_719_849_600_000);
        let utc = resolve_floating_local_to_utc_ms("2024-01-15-12:00", &zone).expect("winter");
        assert_eq!(utc, 1_705_338_000_000);
    }

    #[test]
    fn instants_resolve_across_full_zone_history() {
        let zone = new_york();
        // The bundled zone database covers the zone's entire history, so far-future instants
        // resolve directly instead of demanding a platform coverage window.
        let far = resolve_floating_local_to_utc_ms("2030-06-01-15:00", &zone).expect("far");
        assert_eq!(far, 1_906_570_800_000);
        // Historical instants resolve under the offset in force at that instant.
        let past = resolve_floating_local_to_utc_ms("1990-01-15-12:00", &zone).expect("past");
        assert_eq!(past, 632_422_800_000);
    }

    #[test]
    fn terminal_and_exhausted_reminders_do_not_schedule_even_with_a_snooze() {
        let mut journal =
            Journal::new("done @2024-01-01-08:00.done and spent @2024-01-01-08:00x2.2");
        let note = journal
            .reader
            .get_memo_projection("memo-1")
            .expect("query")
            .expect("memo");
        assert_eq!(note.reminders.len(), 2);
        for reminder in note.reminders {
            journal
                .snooze
                .bind_until("gen", &reminder.opaque_id, i64::MAX)
                .expect("snooze");
        }
        assert_eq!(
            journal.plan("2024-01-03-10:00", "gen", 4).alarms,
            Vec::new()
        );
    }

    #[test]
    fn missed_fires_emit_one_catch_up_per_definition_with_a_stable_identity() {
        let journal = Journal::new("@2024-01-01-09:00rd and @2024-01-01-09:00x3i10");
        let first = journal.plan("2024-01-08-12:00", "gen", 8);
        let later = journal.plan("2024-01-08-12:05", "gen", 8);
        assert_eq!(first.alarms.len(), 2);
        assert!(first.alarms.iter().all(|alarm| alarm.is_catch_up));
        assert_eq!(first.alarms.len(), later.alarms.len());
        for (a, b) in first.alarms.iter().zip(&later.alarms) {
            assert_eq!(a.occurrence_id, b.occurrence_id);
            assert_eq!(b.trigger_at_utc_ms - a.trigger_at_utc_ms, 300_000);
        }
    }

    #[test]
    fn the_next_firing_and_the_catch_up_have_separate_platform_identities() {
        let journal = Journal::new("@2024-01-01-09:00x3i10");
        let plan = journal.plan("2024-01-01-09:05", "gen-occ", 8);
        let [missed, future] = plan.alarms.as_slice() else {
            panic!("expected catch-up and scheduled firing")
        };
        assert!(missed.is_catch_up);
        assert!(!future.is_catch_up);
        assert_ne!(missed.occurrence_id, future.occurrence_id);
        assert_eq!(missed.opaque_id, future.opaque_id);
        assert_eq!(
            future.trigger_at_utc_ms,
            resolve_floating_local_to_utc_ms("2024-01-01-09:10", &new_york()).expect("next due")
        );
        let tomorrow = journal.plan("2024-01-01-09:05", "new-generation", 8);
        assert_ne!(
            missed.occurrence_id,
            tomorrow.alarms.first().expect("catch-up").occurrence_id
        );
    }

    #[test]
    fn the_window_keeps_the_earliest_alarms_regardless_of_input_order_and_breaks_ties_by_identity()
    {
        let journal = Journal::new(
            "last @2024-08-02-10:00\nmiddle @2024-08-01-10:00\nfirst @2024-08-01-10:00",
        );
        let full = journal.plan("2024-08-01-09:45", "gen", 3);
        assert_eq!(full.alarms.len(), 3);
        assert_eq!(full.dropped_count, 0);
        let [a, b, c] = full.alarms.as_slice() else {
            panic!("missing alarms")
        };
        assert_eq!(
            a.trigger_at_utc_ms,
            resolve_floating_local_to_utc_ms("2024-08-01-10:00", &new_york()).expect("due")
        );
        assert!(!a.is_catch_up);
        assert_eq!(a.trigger_at_utc_ms, b.trigger_at_utc_ms);
        assert!(a.opaque_id < b.opaque_id);
        assert!(b.trigger_at_utc_ms < c.trigger_at_utc_ms);
        for limit in [1, 2] {
            let small = journal.plan("2024-08-01-09:45", "gen", limit);
            assert_eq!(small.alarms, full.alarms.get(..limit).expect("prefix"));
            assert_eq!(
                small.dropped_count,
                u32::try_from(3 - limit).expect("count")
            );
        }
    }

    #[test]
    fn a_snooze_overrides_only_the_selected_definition_in_its_generation() {
        let mut journal = Journal::new("@2024-08-01-10:00 and @2024-08-01-10:30");
        let when = "2024-08-01-09:45";
        let before = journal.plan(when, "gen-a", 4);
        let [first, other] = before.alarms.as_slice() else {
            panic!("two reminders")
        };
        let until = first.trigger_at_utc_ms + 3_600_000;
        journal
            .snooze
            .bind_until("gen-a", &first.opaque_id, until)
            .expect("snooze");
        let updated = journal.plan(when, "gen-a", 4);
        assert_eq!(updated.alarms.first(), Some(other));
        let last = updated.alarms.last().expect("snoozed");
        assert_eq!(last.opaque_id, first.opaque_id);
        assert_eq!(last.trigger_at_utc_ms, until);
        let foreign = journal.plan(when, "gen-b", 4);
        assert_eq!(
            foreign
                .alarms
                .first()
                .expect("original time")
                .trigger_at_utc_ms,
            first.trigger_at_utc_ms
        );
    }

    #[test]
    fn corrupt_snooze_pauses_scheduling_until_explicit_recovery() {
        let journal = Journal::new("@2024-06-01-15:00");
        let dir = tempdir().expect("dir");
        let file = dir.path().join("reminder_snooze.v1.json");
        std::fs::write(&file, b"not-json").expect("corrupt");
        let mut store = SnoozeStore::open_app_private(dir.path()).expect("open");
        let query = Journal::query("2024-06-01-10:00", "gen-a", 4);
        let err = journal
            .reader
            .reminder_window(&query, &store)
            .expect_err("recovery pauses planning");
        assert_eq!(err.code(), "reminder_recovery_needed");
        let err = store
            .bind_until("gen-a", "rem-corrupt", 1)
            .expect_err("writes are paused");
        assert_eq!(err.code(), "reminder_recovery_needed");
        store.recover().expect("explicit recovery");
        assert_eq!(
            journal
                .reader
                .reminder_window(&query, &store)
                .expect("recovered")
                .1
                .plan
                .alarms
                .len(),
            1
        );
        let evidence = std::fs::read_dir(dir.path())
            .expect("inspect recovery")
            .map(|e| e.expect("entry").path())
            .find(|p| p != &file)
            .expect("corrupt payload preserved");
        assert_eq!(std::fs::read(evidence).expect("quarantine"), b"not-json");
        store
            .bind_until("gen-a", "rem-corrupt", 77)
            .expect("new snooze");
        let reopened = SnoozeStore::open_app_private(dir.path()).expect("reopen");
        assert_eq!(reopened.snooze_until("gen-a", "rem-corrupt"), Some(77));
        assert_eq!(reopened.snooze_until("gen-b", "rem-corrupt"), None);
    }
}
