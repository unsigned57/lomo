//! Bounded alarm selection, floating-local time resolution, and app-private snooze state.

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

use jiff::tz::{AmbiguousOffset, TimeZone};
use lomo_core::{ErrorCategory, LomoError, RetryDisposition};
use lomo_workspace::{
    ReminderReference, ReminderTokenFacts, ReminderTokenMutation, reminder_token_facts,
};
use serde::{Deserialize, Serialize};

/// Number of reminder alarms the rolling window emits per plan.
///
/// The window refills on the next plan query after an occurrence fires or is cancelled; alarms
/// beyond the window are reported via [`ReminderPlan::dropped_count`] rather than silently
/// discarded.
pub const REMINDER_ROLLING_WINDOW: usize = 64;

/// Query for a rolling-window reminder plan.
#[derive(Debug, Clone)]
pub struct ReminderQuery {
    pub now_utc_ms: i64,
    /// Zone the floating `due_at_local` walls are resolved against. The full IANA database
    /// entry (not a platform-supplied transition slice) so resolution coverage is the zone's
    /// entire history, not a bounded window.
    pub zone: TimeZone,
    /// Maximum alarms to emit across all sessions (rolling window).
    pub rolling_window: usize,
    /// Durable workspace generation (`WorkspaceGenerationId` hex) the plan is issued under.
    pub workspace_generation: String,
}

/// One platform alarm the adapter must schedule.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlannedAlarm {
    /// Identity of this single firing:
    /// `{generation}\u{1f}{opaque_id}\u{1f}{occurrence instant}` where the occurrence instant
    /// is the scheduled trigger for future alarms and the *missed* trigger instant for
    /// catch-ups, so re-planning an overdue moment reproduces the same identity. Distinct
    /// from the definition identity so cancellation/dedup never relies on a process cache or
    /// a bare 32-bit request-code hash.
    pub occurrence_id: String,
    pub opaque_id: String,
    pub memo_identity: String,
    pub trigger_at_utc_ms: i64,
    /// True when this fire recovers a missed moment (at most one per session per plan).
    pub is_catch_up: bool,
}

/// Platform schedule plan owned by Rust.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReminderPlan {
    pub alarms: Vec<PlannedAlarm>,
    /// Future alarms omitted because the rolling window is full. Never silently dropped — a
    /// non-zero value means the platform must re-plan after the earliest in-window occurrence
    /// completes or is cancelled, which refills the window.
    pub dropped_count: u32,
    pub workspace_generation: String,
}

/// Maximum persisted snooze bindings; the store refuses new bindings past this bound.
const MAX_SNOOZE_ENTRIES: usize = 1024;

/// App-private snooze binding key as a single string map key (JSON object keys must be strings).
/// Format: `{workspace_generation}\u{1f}{opaque_id}`
fn snooze_key(workspace_generation: &str, opaque_id: &str) -> String {
    format!("{workspace_generation}\u{1f}{opaque_id}")
}

/// Deterministic occurrence identity for one planned firing.
fn occurrence_id(workspace_generation: &str, opaque_id: &str, trigger_at_utc_ms: i64) -> String {
    format!("{workspace_generation}\u{1f}{opaque_id}\u{1f}{trigger_at_utc_ms}")
}

/// App-private snooze state. Bound to workspace generation + reminder definition id.
///
/// A corrupt payload never blocks workspace reads/writes: the file is kept in place as evidence,
/// the store reports [`SnoozeStore::recovery_pending`], and planning/snooze commands fail closed
/// with `reminder_recovery_needed` until [`SnoozeStore::recover`] quarantines the evidence.
#[derive(Debug, PartialEq, Eq)]
pub struct SnoozeStore {
    path: PathBuf,
    entries: BTreeMap<String, i64>,
    recovery_pending: bool,
}

impl SnoozeStore {
    /// Opens or creates snooze state under an **application-private** directory (never `.lomo`).
    ///
    /// # Errors
    ///
    /// Returns storage errors when the path cannot be read/created. A corrupt payload does not
    /// error: it marks the store `recovery_pending` instead so scheduling pauses until
    /// [`SnoozeStore::recover`] is invoked explicitly.
    pub fn open_app_private(app_private_dir: impl AsRef<Path>) -> Result<Self, LomoError> {
        let dir = app_private_dir.as_ref();
        if dir_is_under_lomo(dir) {
            return Err(reminder_validation(
                "snooze_in_lomo_forbidden",
                "snooze state must not live under .lomo",
            ));
        }
        fs::create_dir_all(dir).map_err(|err| {
            reminder_storage(
                "snooze_dir_create_failed",
                &format!("create snooze dir: {err}"),
            )
        })?;
        let path = dir.join("reminder_snooze.v1.json");
        let mut store = Self {
            path: path.clone(),
            entries: BTreeMap::new(),
            recovery_pending: false,
        };
        if path.exists() {
            let bytes = fs::read(&path).map_err(|err| {
                reminder_storage("snooze_read_failed", &format!("read snooze file: {err}"))
            })?;
            match serde_json::from_slice::<BTreeMap<String, i64>>(&bytes) {
                Ok(decoded) => store.entries = decoded,
                // Corrupt bytes stay in place as evidence; recovery is an explicit entry point.
                Err(_) => store.recovery_pending = true,
            }
        }
        Ok(store)
    }

    /// Opens snooze state and immediately quarantines a corrupt payload, returning a ready store.
    ///
    /// This is the explicit recovery entry: the corrupt file is renamed aside (preserved), then a
    /// fresh empty store is persisted. It is never invoked implicitly by planning.
    ///
    /// # Errors
    ///
    /// Storage errors when the path cannot be read/created/quarantined.
    pub fn recover_app_private(app_private_dir: impl AsRef<Path>) -> Result<Self, LomoError> {
        let mut store = Self::open_app_private(app_private_dir)?;
        store.recover()?;
        Ok(store)
    }

    /// True when a corrupt payload was found and scheduling must pause until [`Self::recover`].
    #[must_use]
    pub const fn recovery_pending(&self) -> bool {
        self.recovery_pending
    }

    /// Quarantines the corrupt payload file and persists a fresh empty store.
    ///
    /// # Errors
    ///
    /// Storage errors when the evidence rename or the fresh persist fails.
    pub fn recover(&mut self) -> Result<(), LomoError> {
        if !self.recovery_pending {
            return Ok(());
        }
        let path = &self.path;
        if path.exists() {
            let name = path.file_name().map_or_else(
                || "reminder_snooze.v1.json".to_owned(),
                |n| n.to_string_lossy().into_owned(),
            );
            // behavior-contract: identity-mint-ok: this file owns the snooze namespace; the
            // stamp is a quarantine-filename uniqueness suffix minted by its owner, never a
            // generation/fence/identity claim.
            let stamp = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map_err(|_error| {
                    reminder_storage(
                        "snooze_quarantine_clock_failed",
                        "system clock is before the unix epoch",
                    )
                })?
                .as_millis();
            let quarantine = path.with_file_name(format!("{name}.corrupt-{stamp}"));
            fs::rename(path, &quarantine).map_err(|err| {
                reminder_storage(
                    "snooze_quarantine_failed",
                    &format!("quarantine corrupt snooze file: {err}"),
                )
            })?;
        }
        self.entries.clear();
        self.recovery_pending = false;
        self.persist()
    }

    /// Lookup snooze-until UTC ms when binding matches.
    #[must_use]
    pub fn snooze_until(&self, workspace_generation: &str, opaque_id: &str) -> Option<i64> {
        self.entries
            .get(&snooze_key(workspace_generation, opaque_id))
            .copied()
    }

    fn ensure_writable(&self) -> Result<(), LomoError> {
        if self.recovery_pending {
            return Err(reminder_recovery_needed(
                "snooze state is quarantined pending explicit recovery",
            ));
        }
        Ok(())
    }

    /// Binds one reminder to an app-private deadline in its workspace generation.
    ///
    /// # Errors
    /// Reports an exhausted live-entry budget, pending recovery or storage failure.
    pub fn bind_until(
        &mut self,
        workspace_generation: &str,
        opaque_id: &str,
        until: i64,
    ) -> Result<(), LomoError> {
        self.ensure_writable()?;
        let key = snooze_key(workspace_generation, opaque_id);
        if !self.entries.contains_key(&key) && self.entries.len() >= MAX_SNOOZE_ENTRIES {
            // The budget bounds live bindings only. An entry whose deadline passed can never
            // suppress or emit an alarm again, so capacity pressure reclaims it instead of
            // turning lifetime snooze count into a durable refusal.
            let now = wall_now_utc_ms()?;
            self.entries.retain(|_, until| *until > now);
            if self.entries.len() >= MAX_SNOOZE_ENTRIES {
                return Err(reminder_validation(
                    "snooze_budget_exhausted",
                    "snooze entry budget exhausted",
                ));
            }
        }
        self.entries.insert(key, until);
        self.persist()
    }

    fn persist(&self) -> Result<(), LomoError> {
        let path = &self.path;
        if let Some(parent) = path.parent()
            && dir_is_under_lomo(parent)
        {
            return Err(reminder_validation(
                "snooze_in_lomo_forbidden",
                "snooze state must not live under .lomo",
            ));
        }
        let bytes = serde_json::to_vec_pretty(&self.entries).map_err(|err| {
            reminder_storage("snooze_encode_failed", &format!("encode snooze: {err}"))
        })?;
        let tmp = path.with_extension("tmp");
        fs::write(&tmp, &bytes).map_err(|err| {
            reminder_storage("snooze_write_failed", &format!("write snooze tmp: {err}"))
        })?;
        fs::rename(&tmp, path).map_err(|err| {
            reminder_storage("snooze_rename_failed", &format!("rename snooze: {err}"))
        })?;
        Ok(())
    }
}

fn dir_is_under_lomo(path: &Path) -> bool {
    path.components()
        .any(|c| c.as_os_str() == lomo_workspace::LOMO_DIR_NAME)
}

/// Owner wall clock used to judge snooze-binding liveness when reclaiming expired entries.
fn wall_now_utc_ms() -> Result<i64, LomoError> {
    let millis = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_error| {
            reminder_storage(
                "snooze_clock_failed",
                "system clock is before the unix epoch",
            )
        })?
        .as_millis();
    i64::try_from(millis)
        .map_err(|_error| reminder_storage("snooze_clock_failed", "system clock exceeds i64 ms"))
}

/// Resolves floating local wall time (`yyyy-MM-dd-HH:mm`) to a UTC instant.
///
/// Policy:
/// - **DST gap** → first valid instant after the gap (the transition instant itself).
/// - **DST overlap** → earlier (first) instant.
///
/// All civil-calendar and DST mathematics is delegated to jiff's bundled zone database; the
/// owner layer only parses the strict grammar and applies the ambiguity policy.
///
/// # Errors
///
/// Validation when the local wall string is malformed or has no valid instant in the zone.
pub fn resolve_floating_local_to_utc_ms(
    due_at_local: &str,
    zone: &TimeZone,
) -> Result<i64, LomoError> {
    let wall = parse_ymd_hm(due_at_local)?;
    match ambiguity_policy(zone, wall) {
        GapPolicy::Compatible(timestamp) => Ok(timestamp.as_millisecond()),
        GapPolicy::Reject => Err(reminder_validation(
            "unresolvable_local_time",
            "floating local time has no valid instant in zone",
        )),
    }
}

/// Owner decision for a floating-local wall that does not map to exactly one instant.
///
/// `Compatible` resolves under the established reminder policy — a gap clamps to the first
/// valid instant after it (the transition instant) and a fold selects the earlier instant —
/// carrying the resolved timestamp. `Reject` means the wall cannot resolve to any instant and
/// the caller fails closed rather than guessing an offset.
enum GapPolicy {
    /// Instant resolved under the compatible reminder policy.
    Compatible(jiff::Timestamp),
    /// The wall has no valid instant in this zone.
    Reject,
}

/// Maps jiff's ambiguity classification onto the owner [`GapPolicy`]. This adapter is the only
/// DST-policy surface in the crate; the underlying offset/transition lookup is jiff's.
fn ambiguity_policy(zone: &TimeZone, wall: jiff::civil::DateTime) -> GapPolicy {
    let ambiguous = zone.to_ambiguous_timestamp(wall);
    match ambiguous.offset() {
        AmbiguousOffset::Gap { after, .. } => {
            // jiff's `earlier` resolves the wall under the post-gap offset, which lands strictly
            // before the transition that closes the gap. Walk forward to the record that
            // actually installs the post-gap offset — its instant is the first valid instant
            // after the gap. Skipping intervening records matters: tzif files contain
            // offset-preserving rule records that are not the gap boundary. This also covers
            // the exact gap-start wall, which the legacy scan excluded through a strict
            // lower-bound comparison.
            let Ok(before_gap) = ambiguous.earlier() else {
                return GapPolicy::Reject;
            };
            zone.following(before_gap)
                .find(|transition| transition.offset() == after)
                .map_or(GapPolicy::Reject, |transition| {
                    GapPolicy::Compatible(transition.timestamp())
                })
        }
        // Unambiguous resolves trivially.
        AmbiguousOffset::Unambiguous { .. } => ambiguous
            .earlier()
            .map_or(GapPolicy::Reject, GapPolicy::Compatible),
        AmbiguousOffset::Fold { .. } => {
            // Fold → the earlier occurrence. The tzif record pair jiff reports is exact in
            // the normal case, but zones whose offset regime was skipped mid-history can name
            // a fold whose earlier "occurrence" has an offset that was never in force
            // (America/Godthab 2023: permanent -02 was adopted in March, yet the October
            // record pair still implies {-01,-02}). Verify the earlier instant actually
            // displays the wall; the only real occurrence is then the later one.
            if let Ok(timestamp) = ambiguous.earlier()
                && displays_wall(zone, timestamp, wall)
            {
                return GapPolicy::Compatible(timestamp);
            }
            match ambiguous.later() {
                Ok(timestamp) if displays_wall(zone, timestamp, wall) => {
                    GapPolicy::Compatible(timestamp)
                }
                _ => GapPolicy::Reject,
            }
        }
    }
}

/// Whether `ts` displays `wall` under the offset actually in force at `ts` — a round-trip
/// check that filters out phantom ambiguity occurrences (see the Fold arm above).
fn displays_wall(zone: &TimeZone, ts: jiff::Timestamp, wall: jiff::civil::DateTime) -> bool {
    ts.to_zoned_datetime(zone.clone()).datetime() == wall
}

/// At most one catch-up per definition, followed by its next future occurrence.
/// A deadline outside the retained window can still affect the omitted count.
#[derive(Debug)]
pub struct ReminderWindow {
    pub plan: ReminderPlan,
    planned_at: i64,
    next_change: Option<i64>,
    limit: usize,
}

impl ReminderWindow {
    /// Reuse only for the same revision, generation, zone and snooze bindings.
    #[must_use]
    pub fn at(&self, now: i64) -> Option<ReminderPlan> {
        if now < self.planned_at || self.next_change.is_some_and(|deadline| now >= deadline) {
            return None;
        }
        let mut plan = self.plan.clone();
        for alarm in &mut plan.alarms {
            if alarm.is_catch_up {
                alarm.trigger_at_utc_ms = now;
            }
        }
        Some(plan)
    }

    fn offer(&mut self, memo_id: &str, opaque_id: &str, trigger: i64) {
        if trigger > self.planned_at {
            self.next_change = Some(self.next_change.map_or(trigger, |old| old.min(trigger)));
        }
        let due = trigger.max(self.planned_at);
        let pending = &mut self.plan.alarms;
        let position = pending.partition_point(|alarm| {
            (alarm.trigger_at_utc_ms, alarm.opaque_id.as_str()) <= (due, opaque_id)
        });
        if pending.len() == self.limit {
            self.plan.dropped_count = self.plan.dropped_count.saturating_add(1);
            if position == self.limit {
                return;
            }
            pending.pop();
        }
        pending.insert(
            position,
            PlannedAlarm {
                occurrence_id: occurrence_id(&self.plan.workspace_generation, opaque_id, trigger),
                opaque_id: opaque_id.to_owned(),
                memo_identity: memo_id.to_owned(),
                trigger_at_utc_ms: due,
                is_catch_up: trigger <= self.planned_at,
            },
        );
    }

    fn consider(
        &mut self,
        memo_id: &str,
        marker: &ReminderReference,
        zone: &TimeZone,
        snooze: &SnoozeStore,
    ) -> Result<(), LomoError> {
        if marker.done || marker.fired_count >= marker.repeat_count {
            return Ok(());
        }
        if let Some(until) = snooze.snooze_until(&self.plan.workspace_generation, &marker.opaque_id)
            && until > self.planned_at
        {
            self.offer(memo_id, &marker.opaque_id, until);
            return Ok(());
        }
        let facts = reminder_token_facts(&marker.token)?;
        if facts.due_at_local != marker.due_at_local
            || facts.repeat_count != marker.repeat_count
            || facts.fired_count != marker.fired_count
            || facts.done != marker.done
            || facts.interval_minutes != marker.interval_minutes
            || facts.recurrence != marker.recurrence
        {
            return Err(reminder_validation(
                "reminder_session_fact_mismatch",
                "session typed facts do not match canonical token",
            ));
        }

        let trigger = trigger_utc_ms(&facts, zone)?;
        self.offer(memo_id, &marker.opaque_id, trigger);
        if trigger <= self.planned_at {
            let next = facts.advance(ReminderTokenMutation::RecordFired)?;
            if !next.done {
                let following = trigger_utc_ms(&next, zone)?;
                if following > self.planned_at {
                    self.offer(memo_id, &marker.opaque_id, following);
                }
            }
        }
        Ok(())
    }
}

pub fn read_window(
    connection: &rusqlite::Connection,
    query: &ReminderQuery,
    snooze: &SnoozeStore,
) -> Result<ReminderWindow, LomoError> {
    if query.rolling_window == 0 {
        return Err(reminder_validation(
            "invalid_rolling_window",
            "rolling_window must be positive",
        ));
    }
    snooze.ensure_writable()?;
    let mut window = ReminderWindow {
        plan: ReminderPlan {
            alarms: Vec::new(),
            dropped_count: 0,
            workspace_generation: query.workspace_generation.clone(),
        },
        planned_at: query.now_utc_ms,
        next_change: None,
        limit: query.rolling_window,
    };
    let mut statement = connection
        .prepare(
            "SELECT memo_id,reminders_json FROM memo INDEXED BY idx_memo_reminders \
         WHERE is_trashed=0 AND pending_operation_id IS NULL AND reminders_json!='[]'",
        )
        .map_err(|error| crate::error::from_sqlite(&error))?;
    let rows = statement
        .query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })
        .map_err(|error| crate::error::from_sqlite(&error))?;
    for row in rows {
        let (memo_id, json) = row.map_err(|error| crate::error::from_sqlite(&error))?;
        let markers: Vec<ReminderReference> = serde_json::from_str(&json).map_err(|error| {
            crate::error::corruption("invalid_reminder_projection", &error.to_string())
        })?;
        for marker in &markers {
            window.consider(&memo_id, marker, &query.zone, snooze)?;
        }
    }
    Ok(window)
}

fn trigger_utc_ms(facts: &ReminderTokenFacts, zone: &TimeZone) -> Result<i64, LomoError> {
    let base = resolve_floating_local_to_utc_ms(&facts.due_at_local, zone)?;
    let step = i64::from(facts.interval_minutes).saturating_mul(60_000);
    Ok(base.saturating_add(i64::from(facts.fired_count).saturating_mul(step)))
}

/// Strict `yyyy-MM-dd-HH:mm` grammar gate → jiff civil datetime.
///
/// The owner grammar owns the shape (width, separators, decimal components). Component ranges,
/// month lengths, and leap days are validated by jiff's checked [`civil::DateTime`](jiff::civil::DateTime)
/// constructor — no hand-rolled calendar table remains in this crate.
fn parse_ymd_hm(text: &str) -> Result<jiff::civil::DateTime, LomoError> {
    let bytes = text.as_bytes();
    if bytes.len() != 16
        || bytes.get(4).copied() != Some(b'-')
        || bytes.get(7).copied() != Some(b'-')
        || bytes.get(10).copied() != Some(b'-')
        || bytes.get(13).copied() != Some(b':')
    {
        return Err(reminder_validation(
            "invalid_due_at_local",
            "due_at_local must be yyyy-MM-dd-HH:mm",
        ));
    }
    // Fixed-width grammar keeps byte indices equal to char indices.
    let year = slice_ascii(bytes, 0, 4)?.parse::<i16>().map_err(|_e| {
        reminder_validation("invalid_due_at_local", "due_at_local year is not decimal")
    })?;
    let component = |start: usize, end: usize| -> Result<i8, LomoError> {
        slice_ascii(bytes, start, end)?.parse::<i8>().map_err(|_e| {
            reminder_validation("invalid_due_at_local", "due_at_local is not decimal")
        })
    };
    jiff::civil::DateTime::new(
        year,
        component(5, 7)?,
        component(8, 10)?,
        component(11, 13)?,
        component(14, 16)?,
        0,
        0,
    )
    .map_err(|_e| {
        reminder_validation(
            "invalid_due_at_local",
            "due_at_local components out of range",
        )
    })
}

fn slice_ascii(bytes: &[u8], start: usize, end: usize) -> Result<&str, LomoError> {
    let slice = bytes.get(start..end).ok_or_else(|| {
        reminder_validation("invalid_due_at_local", "due_at_local slice out of range")
    })?;
    std::str::from_utf8(slice)
        .map_err(|_e| reminder_validation("invalid_due_at_local", "due_at_local slice is not utf8"))
}

fn reminder_validation(code: &str, diagnostic: &str) -> LomoError {
    match LomoError::from_platform_boundary(
        ErrorCategory::Validation,
        code,
        RetryDisposition::Never,
        None,
        None,
        diagnostic,
    ) {
        Ok(error) | Err(error) => error,
    }
}

fn reminder_storage(code: &str, diagnostic: &str) -> LomoError {
    match LomoError::from_platform_boundary(
        ErrorCategory::Storage,
        code,
        RetryDisposition::Never,
        None,
        None,
        diagnostic,
    ) {
        Ok(error) | Err(error) => error,
    }
}

/// Corrupt snooze state requires an explicit recovery action before scheduling resumes.
fn reminder_recovery_needed(diagnostic: &str) -> LomoError {
    match LomoError::from_platform_boundary(
        ErrorCategory::Corruption,
        "reminder_recovery_needed",
        RetryDisposition::AfterUserAction,
        None,
        None,
        diagnostic,
    ) {
        Ok(error) | Err(error) => error,
    }
}
