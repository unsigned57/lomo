mod support;

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed on missing facts"
)]
mod tests {
    use crate::support::TestWorkspace;
    use lomo_application::{CreateMemoRequest, WorkspaceSession};
    use lomo_core::{OperationId, RelativeWorkspacePath};
    use lomo_workspace::{MemoId, ReminderTokenMutation};

    const NOW: i64 = 1_784_547_900_000;
    const PATH: &str = "2026_07_20.md";

    fn seed(ctx: &TestWorkspace, op: &str, body: &str) -> MemoId {
        let note = ctx
            .session
            .create_memo(CreateMemoRequest {
                operation_id: OperationId::parse(op).expect("operation"),
                relative_path: Some(RelativeWorkspacePath::parse(PATH).expect("journal")),
                time_token: Some("10:45:00".to_owned()),
                content: body.to_owned(),
                expected_document_fingerprint: None,
                pinned: false,
                pending_promotes: Vec::new(),
                chronology_epoch_ms: None,
                date_format: None,
                timestamp_format: None,
            })
            .expect("create");
        ctx.session.settle_workspace().expect("settle");
        note.memo_id
    }

    #[test]
    fn planning_uses_the_reminder_index_and_addresses_the_durable_memo() {
        let ctx = TestWorkspace::open("reminder-plan").expect("workspace");
        let id = seed(&ctx, "due", "alarm @2026-07-21-10:45");
        let first = ctx.session.reminder_plan(Some(NOW)).expect("plan");
        assert_eq!(first.alarms.len(), 1);
        assert_eq!(
            first.alarms.first().expect("alarm").memo_identity,
            id.as_str()
        );
        assert_eq!(ctx.session.reminder_plan(Some(NOW)).expect("replan"), first);
        let stats = ctx.session.projection_query_stats().expect("read budget");
        assert!(stats.reminder_builds <= 1);
        assert_eq!(stats.summary_walks, 0);
        let second = seed(&ctx, "another", "another @2026-07-22-10:45");
        let fresh = ctx
            .session
            .reminder_plan(Some(NOW))
            .expect("replan after edit");
        assert_eq!(fresh.alarms.len(), 2);
        assert!(
            fresh
                .alarms
                .iter()
                .any(|alarm| alarm.memo_identity == second.as_str())
        );
        assert_eq!(
            ctx.session
                .projection_query_stats()
                .expect("read budget")
                .summary_walks,
            0
        );
    }

    #[test]
    fn retrying_a_fire_acknowledges_one_edit_even_after_reopening() {
        let ctx = TestWorkspace::open("reminder-fire").expect("workspace");
        let id = seed(
            &ctx,
            "fire-target",
            "保留前文 @2026-07-20-10:45x2#0123456789abcdef and tail",
        );
        let plan = ctx.session.reminder_plan(Some(NOW)).expect("plan");
        let alarm = plan.alarms.first().expect("alarm");
        let fire = |session: &WorkspaceSession| {
            session
                .mutate_reminder(
                    OperationId::parse("fire-once").expect("op"),
                    &id,
                    &alarm.opaque_id,
                    ReminderTokenMutation::RecordFired,
                )
                .expect("record fire")
                .expect("commit")
        };
        let first = fire(&ctx.session);
        ctx.session.settle_workspace().expect("persist");
        drop(ctx.session);
        let reopened = WorkspaceSession::open(ctx.config, ctx.executor).expect("reopen");
        assert_eq!(fire(&reopened).event_sequence, first.event_sequence);
        let memo = reopened.get_memo(&id).expect("read").expect("target");
        assert_eq!(
            memo.body,
            "保留前文 @2026-07-20-10:45x2.1#0123456789abcdef and tail"
        );
        let next = reopened.reminder_plan(Some(NOW)).expect("replan");
        assert_eq!(
            next.alarms.first().expect("next alarm").memo_identity,
            id.as_str()
        );
        assert_eq!(
            reopened
                .list_history(&id, None, 5)
                .expect("history")
                .items
                .len(),
            2
        );
    }

    #[test]
    fn an_external_edit_after_scheduling_cannot_be_overwritten_by_an_alarm() {
        let ctx = TestWorkspace::open("reminder-external").expect("workspace");
        let id = seed(&ctx, "alarm", "text @2026-07-20-10:45x2#0123456789abcdef");
        let plan = ctx.session.reminder_plan(Some(NOW)).expect("plan");
        let alarm = plan.alarms.first().expect("alarm");
        let file = ctx.workspace_path.join(PATH);
        let replacement = "- 10:45:00\nedited elsewhere\n";
        std::fs::write(&file, replacement).expect("other writer");
        let error = ctx
            .session
            .mutate_reminder(
                OperationId::parse("late-alarm").expect("op"),
                &id,
                &alarm.opaque_id,
                ReminderTokenMutation::MarkDone,
            )
            .expect_err("conflict");
        assert_eq!(error.category(), lomo_core::ErrorCategory::Conflict);
        assert_eq!(
            std::fs::read_to_string(file).expect("read journal"),
            replacement
        );
    }

    #[test]
    fn a_legacy_repeating_reminder_keeps_its_surrounding_text_and_advances_once() {
        let ctx = TestWorkspace::open("reminder-legacy").expect("workspace");
        let id = seed(&ctx, "legacy", "keep me @2026-07-20-10:45x2rd and this");
        let plan = ctx.session.reminder_plan(Some(NOW)).expect("plan");
        let alarm = plan.alarms.first().expect("catch-up alarm");
        assert!(alarm.is_catch_up);
        ctx.session
            .mutate_reminder(
                OperationId::parse("fire").expect("op"),
                &id,
                &alarm.opaque_id,
                ReminderTokenMutation::RecordFired,
            )
            .expect("record fire")
            .expect("commit");
        let note = ctx.session.get_memo(&id).expect("read").expect("target");
        assert!(note.body.starts_with("keep me "));
        assert!(note.body.ends_with(" and this"));
        let reminder = note.summary.reminders.first().expect("reminder");
        assert_eq!(reminder.fired_count, 1);
        assert!(reminder.embedded_id.is_some());
    }

    #[test]
    fn time_moves_both_ways_and_snoozing_changes_the_alarm_without_editing_the_note() {
        let ctx = TestWorkspace::open("reminder-clock").expect("workspace");
        let id = seed(
            &ctx,
            "timed",
            "upcoming @2026-07-20-11:46x2#0123456789abcdef",
        );
        let plan = |time| ctx.session.reminder_plan(Some(time)).expect("plan");
        let first = plan(NOW);
        let upcoming = first.alarms.first().expect("future trigger");
        assert_eq!(upcoming.trigger_at_utc_ms, NOW + 60_000);
        let late = plan(NOW + 60_001);
        assert_eq!(late.alarms.len(), 2);
        let later = plan(NOW + 63_000);
        let missed = later.alarms.first().expect("catch-up");
        assert!(missed.is_catch_up);
        assert_eq!(missed.trigger_at_utc_ms, NOW + 63_000);
        assert_eq!(missed.occurrence_id, upcoming.occurrence_id);
        assert_eq!(plan(NOW), first);
        let path = ctx.workspace_path.join(PATH);
        let bytes = std::fs::read(&path).expect("source");
        let mut snooze =
            lomo_store::SnoozeStore::open_app_private(&ctx.config.state_dir).expect("store");
        snooze
            .bind_until(
                ctx.config.workspace_generation.as_str(),
                &upcoming.opaque_id,
                NOW + 90_000,
            )
            .expect("bind");
        let snoozed = plan(NOW + 62_000);
        assert_eq!(snoozed.alarms.len(), 1);
        assert_eq!(
            snoozed.alarms.first().expect("snoozed").trigger_at_utc_ms,
            NOW + 90_000
        );
        let expired = plan(NOW + 90_000);
        assert!(expired.alarms.first().expect("expired").is_catch_up);
        assert_eq!(std::fs::read(&path).expect("read source"), bytes);
        assert_eq!(
            ctx.session
                .get_memo(&id)
                .expect("read")
                .expect("memo")
                .summary
                .content_revision,
            1
        );
    }

    #[test]
    fn a_deadline_beyond_the_window_still_updates_the_number_of_omitted_alarms() {
        let ctx = TestWorkspace::open("reminder-overflow").expect("workspace");
        let mut body = (1..=64_u32)
            .map(|index| format!("past @2026-07-19-12:00#{index:016x}"))
            .collect::<Vec<_>>()
            .join("\n");
        body.push_str("\nnext @2026-07-20-11:46x2#abcdef0123456789");
        seed(&ctx, "overflow", &body);
        let plan = |time| ctx.session.reminder_plan(Some(time)).expect("plan");
        let before = plan(NOW);
        assert_eq!(before.alarms.len(), 64);
        assert_eq!(before.dropped_count, 1);
        assert!(before.alarms.iter().all(|item| item.is_catch_up));
        let after = plan(NOW + 60_001);
        assert_eq!(after.alarms.len(), 64);
        assert_eq!(after.dropped_count, 2);
        assert_eq!(plan(NOW + 11 * 60_000).dropped_count, 1);
    }
}
