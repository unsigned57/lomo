package com.lomo.data.reminder

import com.lomo.domain.model.Recurrence
import com.lomo.domain.repository.ReminderTokenFactory
import com.lomo.nativebridge.ReminderTokenBuildRequest
import com.lomo.nativebridge.buildReminderToken
import java.time.LocalDateTime

/** Conversion-only adapter: domain fields → workspace owner token grammar. */
class OwnerReminderTokenFactory : ReminderTokenFactory {
    override val defaultIntervalMinutes: Int
        get() = com.lomo.nativebridge.reminderDefaultIntervalMinutes().toInt()

    override fun buildInsertToken(
        dueAt: LocalDateTime,
        repeatCount: Int,
        intervalMinutes: Int,
        recurrence: Recurrence,
    ): String = buildReminderToken(
        ReminderTokenBuildRequest(
            dueAtLocal = dueAt.format(REMINDER_DUE_AT_FORMATTER),
            repeatCount = repeatCount.toUInt(),
            firedCount = 0u,
            done = false,
            intervalMinutes = intervalMinutes.toUInt(),
            recurrence = recurrence.toNativeRecurrence(),
        ),
    )

    override fun dueAt(token: String): LocalDateTime =
        LocalDateTime.parse(com.lomo.nativebridge.reminderDueAtLocal(token), REMINDER_DUE_AT_FORMATTER)
}
