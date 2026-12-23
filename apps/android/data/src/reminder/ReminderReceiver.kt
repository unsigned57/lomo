package com.lomo.data.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lomo.data.engine.store.StoreReadPort
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.ReminderCoordinator
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

class ReminderAlarmReceiver : ReminderReceiver(ReminderIntents.ACTION_FIRE)

class ReminderActionReceiver : ReminderReceiver(ReminderIntents.ACTION_SNOOZE, ReminderIntents.ACTION_DONE)

sealed class ReminderReceiver(private vararg val actions: String) :
    BroadcastReceiver(),
    KoinComponent {
    private val runner: ReminderAsyncRunner by inject()
    private val handler: ReminderBroadcastHandler by inject()

    final override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action?.takeIf { it in actions } ?: return
        val memo = intent.getStringExtra(ReminderIntents.EXTRA_MEMO_ID) ?: return
        val reminder = intent.getStringExtra(ReminderIntents.EXTRA_REMINDER_ID) ?: return
        val occurrence = intent.getStringExtra(ReminderIntents.EXTRA_OCCURRENCE_ID)
        val command = ReminderIntents.parseAction(action, occurrence) ?: return
        runner.launch(
            goAsync(),
            onResult = { result ->
                if (result is ReminderReceiverWorkResult.Failed) {
                    Timber.w(result.cause, "Reminder %s failed for memo %s", action, memo)
                }
            },
        ) {
            handler.handle(command, memo, reminder)
        }
    }
}

internal class ReminderBroadcastHandler(
    private val engine: EngineReadinessRepository,
    private val store: StoreReadPort,
    private val reminders: ReminderCoordinator,
    private val notifier: ReminderNotifier,
) {
    suspend fun handle(action: ReminderAction, memoId: String, reminderId: String) {
        if (engine.requestEngineStart() !is EngineReadiness.Ready) {
            Timber.i("Reminder skipped while workspace is unavailable")
            return
        }
        when (action) {
            is ReminderAction.Fire -> return deliver(memoId, reminderId, action.occurrence)
            is ReminderAction.Snooze -> reminders.snooze(memoId, reminderId)
            is ReminderAction.Done -> reminders.markDone(memoId, reminderId)
        }
        notifier.cancel(ReminderRequestCodePolicy.notificationId(memoId, reminderId), action.occurrence)
    }

    private suspend fun deliver(memoId: String, reminderId: String, occurrence: String) {
        val summary = store.getMemo(memoId)?.summary ?: return
        if (summary.isPending || summary.isTrashed) return
        val marker = summary.reminders.singleOrNull { it.reference.opaqueId == reminderId } ?: return
        if (!marker.isExhausted) {
            when (val result = notifier.showFor(memoId, marker, occurrence, summary.bodyPreview)) {
                ReminderDelivery.Delivered -> reminders.recordFired(memoId, reminderId)
                is ReminderDelivery.NotDelivered -> Timber.w("Reminder remains pending: %s", result.cause)
            }
        }
    }
}
