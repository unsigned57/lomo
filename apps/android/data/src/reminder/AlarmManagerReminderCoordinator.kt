package com.lomo.data.reminder

import com.lomo.data.engine.store.StorePort
import com.lomo.data.local.datastore.LomoReminderPreferencesStore
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.ReminderInterval
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.ReminderCoordinator
import com.lomo.domain.repository.WorkspaceMutationLease
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.ReminderTokenMutationKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import timber.log.Timber

/** The engine commits tokens and computes occurrences. The ledger tracks platform delivery. */
class AlarmManagerReminderCoordinator(
    private val storePort: StorePort,
    private val readiness: EngineReadinessRepository,
    private val reminderPreferences: LomoReminderPreferencesStore,
    appScope: CoroutineScope,
    private val rollingWindow: ReminderRollingWindowScheduler,
    private val mutationLease: WorkspaceMutationLease,
    private val dispatcherProvider: DispatcherProvider,
) : ReminderCoordinator {
    override val globalInterval: StateFlow<ReminderInterval> =
        reminderPreferences.reminderInterval.stateIn(
            scope = appScope,
            started = SharingStarted.Eagerly,
            initialValue = ReminderInterval.DEFAULT,
        )

    override suspend fun setGlobalInterval(interval: ReminderInterval) {
        reminderPreferences.updateReminderInterval(interval)
    }

    override suspend fun syncForMemo(memoId: String) = withContext(dispatcherProvider.io) {
        val alarms = withSnoozeRecovery { queryRustPlan(System.currentTimeMillis()) }
        rollingWindow.applyPlanForMemos(setOf(memoId), alarms).reportOutcome("syncForMemo($memoId)")
    }

    override suspend fun cancelForMemo(memoId: String, reminderIds: Set<String>) = withContext(dispatcherProvider.io) {
        rollingWindow.cancelForMemo(memoId, reminderIds)
    }

    override suspend fun rebuildAll() = withContext(dispatcherProvider.io) {
        val alarms = withSnoozeRecovery { queryRustPlan(System.currentTimeMillis()) }
        // A reboot or force-stop can remove OS alarms while the ledger survives. A full
        // restoration must re-register the plan, rather than treating ledger equality as
        // proof that AlarmManager still holds it. Query first so failures preserve alarms.
        rollingWindow.cancelAll()
        rollingWindow.applyPlan(alarms).reportOutcome("rebuildAll")
    }

    /**
     * Writes the durable snooze binding through the Rust session, then re-plans so the snoozed
     * occurrence is scheduled from durable state rather than a Kotlin-side ad-hoc alarm. The
     * deadline instant is computed on the owner clock from the validated duration preference.
     */
    override suspend fun snooze(memoId: String, reminderId: String) = withContext(dispatcherProvider.io) {
        val interval = reminderPreferences.reminderInterval.first()
        withSnoozeRecovery { storePort.snoozeReminder(reminderId, interval) }
        syncForMemo(memoId)
    }

    /**
     * Execution receipts are never dropped: mode mix and platform fallbacks are the only
     * observable signal that AlarmManager degraded delivery, and the unchanged/cancelled
     * counts prove whether a re-plan was a real transition or a no-op.
     */
    private fun RollingWindowApplyResult.reportOutcome(operation: String) {
        scheduled.forEach { result ->
            if (result.platformError != null) {
                Timber.tag(TAG).w(
                    "Reminder occurrence scheduled as %s after platform error: %s",
                    result.mode,
                    result.platformError,
                )
            }
        }
        Timber.tag(TAG).d(
            "%s applied: scheduled=%d unchanged=%d cancelled=%d",
            operation,
            scheduled.size,
            unchangedCount,
            cancelledCount,
        )
    }

    /**
     * Durable snooze corruption pauses planning with `reminder_recovery_needed`. Recovery is an
     * explicit FFI transition: the corrupt payload is quarantined as evidence and a fresh store is
     * persisted, then the observing tick still fails closed. Replanning inside the same call would
     * schedule overdue catch-ups against a store whose bindings were just quarantined, which is
     * exactly the premature ringing the pause exists to prevent; the next scheduled tick plans
     * normally from the recovered store.
     */
    private fun <T> withSnoozeRecovery(block: () -> T): T = try {
        block()
    } catch (failure: EngineCommandFailureException) {
        if (failure.failure.code != REMINDER_RECOVERY_NEEDED) throw failure
        storePort.recoverReminderSnooze()
        Timber.tag(TAG).w(
            failure,
            "Reminder snooze store quarantined; this tick is paused until the next plan",
        )
        throw failure
    }

    private fun queryRustPlan(nowMillis: Long): List<PlannedReminderAlarm> {
        readiness.workspaceAuthority.value
            ?: error("Reminder planning requires an active workspace authority")
        // Time-zone facts, session set, rolling window, and generation are owned by the Rust
        // session plan; Kotlin only supplies the wall clock instant and applies the result.
        val plan = storePort.queryReminderPlan(nowMillis)
        if (plan.droppedCount > 0) {
            // Occurrences beyond the rolling window are reported, never silently dropped: the
            // window refills on the next plan query once an in-window occurrence fires or is
            // cancelled (syncForMemo/rebuildAll re-run this same query).
            Timber.tag(TAG).w(
                "Reminder rolling window full: %d occurrence(s) deferred for refill " +
                    "(workspaceGeneration=%s, earliestInWindow=%s)",
                plan.droppedCount,
                plan.workspaceGeneration,
                plan.alarms.minOfOrNull { it.triggerAtUtcMs },
            )
        }
        return plan.alarms.map { alarm ->
            PlannedReminderAlarm(
                occurrenceId = alarm.occurrenceId,
                memoId = alarm.memoIdentity,
                reminderId = alarm.opaqueId,
                triggerAtUtcMillis = alarm.triggerAtUtcMs,
                isCatchUp = alarm.isCatchUp,
            )
        }
    }

    override suspend fun markDone(memoId: String, reminderId: String) {
        applyAction(memoId, reminderId, ReminderTokenMutationKind.MARK_DONE)
    }

    override suspend fun recordFired(memoId: String, reminderId: String) {
        applyAction(memoId, reminderId, ReminderTokenMutationKind.RECORD_FIRED)
    }

    private suspend fun applyAction(memoId: String, reminderId: String, mutation: ReminderTokenMutationKind) {
        mutationLease.withWrite {
            withContext(dispatcherProvider.io) {
                if (storePort.mutateReminder(MemoOperationId.mint().value, memoId, reminderId, mutation)) {
                    syncForMemo(memoId)
                }
            }
        }
    }

    private companion object {
        const val TAG = "ReminderScheduler"
        const val REMINDER_RECOVERY_NEEDED = "reminder_recovery_needed"
    }
}
