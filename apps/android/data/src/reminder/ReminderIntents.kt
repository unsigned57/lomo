package com.lomo.data.reminder

import com.lomo.domain.model.ReminderDeepLink

internal object ReminderIntents {
    const val ACTION_FIRE = "com.lomo.reminder.action.FIRE"

    /** The open deep link is a cross-module contract owned by [ReminderDeepLink]. */
    const val ACTION_OPEN = ReminderDeepLink.ACTION_OPEN
    const val ACTION_SNOOZE = "com.lomo.reminder.action.SNOOZE"
    const val ACTION_DONE = "com.lomo.reminder.action.DONE"
    const val EXTRA_MEMO_ID = ReminderDeepLink.EXTRA_MEMO_ID
    const val EXTRA_REMINDER_ID = "reminder_id"
    const val EXTRA_OCCURRENCE_ID = "occurrence_id"
    const val ALARM_DATA_URI_PREFIX = "lomo-reminder://alarm/"
    const val NOTIFICATION_CHANNEL_ID = "lomo.reminder"

    fun parseAction(action: String, occurrence: String?): ReminderAction? = when (action) {
        ACTION_FIRE -> occurrence?.let(ReminderAction::Fire)
        ACTION_SNOOZE -> ReminderAction.Snooze(occurrence)
        ACTION_DONE -> ReminderAction.Done(occurrence)
        else -> null
    }
}

internal sealed interface ReminderAction {
    val occurrence: String?

    data class Fire(override val occurrence: String) : ReminderAction
    data class Snooze(override val occurrence: String?) : ReminderAction
    data class Done(override val occurrence: String?) : ReminderAction
}
