//! Reminder planning and Markdown token advancement through shared memo updates.

use lomo_core::{LomoError, OperationId, RelativeWorkspacePath};
use lomo_store::{REMINDER_ROLLING_WINDOW, ReminderPlan, ReminderQuery, SnoozeStore};
use lomo_workspace::{
    DocumentPatchCommand, MemoId, ReminderTokenMutation, plan_reminder_token_mutation,
};

use crate::{
    error::{storage, validation},
    session::{MemoEdit, WorkspaceSession, update_result},
    transaction::payload_digest,
    types::{MemoVersion, UpdateMemoResult},
    workspace_io::epoch_millis,
};

/// Snooze option vocabulary the platform may offer and apply — the complete value domain
/// for durable snooze durations (B-05/P-25, R-08).
///
/// A snooze duration is never an arbitrary millisecond count: the owner option set decides
/// which intervals exist, and every FFI/UI surface passes the enum rather than re-encoding
/// or re-validating milliseconds.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SnoozeInterval {
    OneMinute,
    ThreeMinutes,
    FiveMinutes,
    FifteenMinutes,
    ThirtyMinutes,
    SixtyMinutes,
}

impl SnoozeInterval {
    /// The complete option set, declaration order — the only legal snooze durations.
    pub const ALL: [Self; 6] = [
        Self::OneMinute,
        Self::ThreeMinutes,
        Self::FiveMinutes,
        Self::FifteenMinutes,
        Self::ThirtyMinutes,
        Self::SixtyMinutes,
    ];

    /// Interval applied when the platform holds no stored preference.
    pub const DEFAULT: Self = Self::FiveMinutes;

    /// Duration in whole milliseconds.
    #[must_use]
    pub const fn millis(self) -> i64 {
        match self {
            Self::OneMinute => 60_000,
            Self::ThreeMinutes => 180_000,
            Self::FiveMinutes => 300_000,
            Self::FifteenMinutes => 900_000,
            Self::ThirtyMinutes => 1_800_000,
            Self::SixtyMinutes => 3_600_000,
        }
    }
}

impl WorkspaceSession {
    /// Commits a reminder action against its current durable identity. An
    /// alarm may outlive its note, its marker, or an already completed reminder.
    ///
    /// # Errors
    /// A changed source, ambiguous identity, or failed transaction cannot be acknowledged.
    pub fn mutate_reminder(
        &self,
        operation_id: OperationId,
        memo_id: &MemoId,
        reminder_id: &str,
        action: ReminderTokenMutation,
    ) -> Result<Option<UpdateMemoResult>, LomoError> {
        if reminder_id.is_empty() {
            return Err(validation(
                "invalid_reminder_id",
                "missing reminder identity",
            ));
        }
        let held = self.lock_edit(memo_id, false)?;
        let digest = payload_digest(&("reminder", &operation_id, memo_id, reminder_id, action))?;
        if let Some(receipt) = self.replay(&held, &operation_id, &digest)? {
            return Ok(Some(update_result(receipt)));
        }
        self.recover_pending(&held)?;
        let Some(summary) = self
            .with_reader(|store| store.get_memo_projection(memo_id.as_str()))?
            .filter(|note| !note.is_trashed && !note.is_pending)
        else {
            return Ok(None);
        };
        let mut markers = summary
            .reminders
            .iter()
            .filter(|marker| marker.opaque_id == reminder_id);
        let Some(marker) = markers.next() else {
            return Ok(None);
        };
        if markers.next().is_some() {
            return Err(validation(
                "ambiguous_reminder",
                "reminder identity is not unique",
            ));
        }
        let replacement = plan_reminder_token_mutation(&marker.token, action)?;
        if replacement == marker.token {
            return Ok(None);
        }
        let loaded = self
            .load_active_document(memo_id, RelativeWorkspacePath::parse(&summary.source_path)?)?;
        loaded.check_baseline(&summary.file_fingerprint)?;
        let reference = loaded
            .memo(memo_id)?
            .reminders()
            .iter()
            .find(|item| item.opaque_id() == reminder_id && item.token() == marker.token)
            .ok_or_else(|| {
                crate::error::conflict("stale_snapshot", "reminder changed since projection")
            })?;
        let command = DocumentPatchCommand::RewriteReminder {
            path: loaded.logical_path.clone(),
            reminder: reference.clone(),
            replacement,
        };
        self.commit_edit(
            &held,
            loaded,
            MemoEdit {
                operation_id,
                digest,
                version: MemoVersion::try_from(&summary)?,
                command,
                pending_promotes: Vec::new(),
            },
        )
        .map(Some)
    }

    /// Plans process-period reminder alarms from projected Markdown tokens.
    ///
    /// # Errors
    /// Zone resolution, token, and projection failures.
    pub fn reminder_plan(&self, now_utc_ms: Option<i64>) -> Result<ReminderPlan, LomoError> {
        let now = match now_utc_ms {
            Some(value) => value,
            None => epoch_millis()?,
        };
        let snooze = SnoozeStore::open_app_private(&self.config.state_dir)?;
        let revision = self.with_store(|store| Ok(store.high_water_revision()))?;
        let cached = self
            .query_projection
            .lock()
            .map_err(|error| storage("query_projection_poisoned", error.to_string()))?
            .reminder_plan_at(revision, &snooze, now);
        if let Some(plan) = cached {
            return Ok(plan);
        }
        let query = ReminderQuery {
            now_utc_ms: now,
            zone: time_zone(&self.config.time_zone)?,
            rolling_window: REMINDER_ROLLING_WINDOW,
            workspace_generation: self.config.workspace_generation.as_str().to_owned(),
        };
        let (stamp, window) = self.with_reader(|store| store.reminder_window(&query, &snooze))?;
        let plan = window.plan.clone();
        // The snapshot used by the reader is authoritative even if a write raced the lookup.
        self.query_projection
            .lock()
            .map_err(|error| storage("query_projection_poisoned", error.to_string()))?
            .record_reminder_window(stamp, snooze, window);
        Ok(plan)
    }

    /// Writes a durable app-private snooze binding (no Markdown rewrite). The platform passes a
    /// [`SnoozeInterval`] owner option; the deadline instant is computed from the owner clock
    /// here so durations outside the vocabulary are unrepresentable.
    ///
    /// # Errors
    /// Snooze storage, recovery-pending, or entry-budget failures.
    pub fn snooze_reminder(
        &self,
        opaque_id: &str,
        interval: SnoozeInterval,
    ) -> Result<(), LomoError> {
        let snooze_until_utc_ms = epoch_millis()?.saturating_add(interval.millis());
        SnoozeStore::open_app_private(&self.config.state_dir)?.bind_until(
            self.config.workspace_generation.as_str(),
            opaque_id,
            snooze_until_utc_ms,
        )
    }

    /// Explicitly recovers corrupt durable snooze state: quarantines the unreadable payload and
    /// persists a fresh empty store. Never invoked implicitly by planning.
    ///
    /// # Errors
    /// Storage failures opening/quarantining/persisting snooze state.
    pub fn recover_reminder_snooze(&self) -> Result<(), LomoError> {
        SnoozeStore::recover_app_private(&self.config.state_dir)?;
        Ok(())
    }
}

/// Resolves the configured IANA zone id. The full bundled zone database is handed to the
/// reminder owner — resolution coverage is the zone's entire history, so no platform-supplied
/// transition window or coverage bound is constructed here.
fn time_zone(zone_id: &str) -> Result<jiff::tz::TimeZone, LomoError> {
    crate::calendar::resolve_zone(zone_id)
        .map_err(|error| validation("unknown_time_zone", error.to_string()))
}
