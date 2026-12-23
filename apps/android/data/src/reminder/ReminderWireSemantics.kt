package com.lomo.data.reminder

import com.lomo.data.engine.WorkspaceRenderBoundaryException
import com.lomo.domain.model.Recurrence
import com.lomo.domain.model.ReminderInterval
import com.lomo.domain.model.ReminderMarker
import com.lomo.domain.model.ReminderReference
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.nativebridge.ReminderSnoozeInterval
import com.lomo.nativebridge.WorkspaceReminderReference
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Boundary codec for the owner `due_at_local` wire field (`yyyy-MM-dd-HH:mm`). This is the single
 * Kotlin format used to decode wire facts for display and to encode caller-supplied local times
 * for owner-issued insert tokens; the grammar itself stays in `lomo-workspace`.
 */
internal val REMINDER_DUE_AT_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd-HH:mm")

/** Maps the owner recurrence wire enum to the domain vocabulary — exhaustive by construction. */
internal fun com.lomo.nativebridge.ReminderRecurrence.toDomainRecurrence(): Recurrence = when (this) {
    com.lomo.nativebridge.ReminderRecurrence.NONE -> Recurrence.NONE
    com.lomo.nativebridge.ReminderRecurrence.DAILY -> Recurrence.DAILY
    com.lomo.nativebridge.ReminderRecurrence.WEEKLY -> Recurrence.WEEKLY
}

/** Maps a domain recurrence choice to the owner wire enum for token construction/mutation. */
internal fun Recurrence.toNativeRecurrence(): com.lomo.nativebridge.ReminderRecurrence = when (this) {
    Recurrence.NONE -> com.lomo.nativebridge.ReminderRecurrence.NONE
    Recurrence.DAILY -> com.lomo.nativebridge.ReminderRecurrence.DAILY
    Recurrence.WEEKLY -> com.lomo.nativebridge.ReminderRecurrence.WEEKLY
}

/** Maps a domain snooze-interval preference to the owner wire option. */
internal fun ReminderInterval.toNativeSnoozeInterval(): ReminderSnoozeInterval = when (this) {
    ReminderInterval.ONE_MINUTE -> ReminderSnoozeInterval.ONE_MINUTE
    ReminderInterval.THREE_MINUTES -> ReminderSnoozeInterval.THREE_MINUTES
    ReminderInterval.FIVE_MINUTES -> ReminderSnoozeInterval.FIVE_MINUTES
    ReminderInterval.FIFTEEN_MINUTES -> ReminderSnoozeInterval.FIFTEEN_MINUTES
    ReminderInterval.THIRTY_MINUTES -> ReminderSnoozeInterval.THIRTY_MINUTES
    ReminderInterval.SIXTY_MINUTES -> ReminderSnoozeInterval.SIXTY_MINUTES
}

internal fun WorkspaceReminderReference.toDomainMarker(): ReminderMarker = ReminderMarker(
    dueAtLocal = dueAtLocal,
    dueAt =
    try {
        LocalDateTime.parse(dueAtLocal, REMINDER_DUE_AT_FORMATTER)
    } catch (error: java.time.format.DateTimeParseException) {
        throw WorkspaceRenderBoundaryException(
            code = "invalid_reminder_due_at",
            message = "Rust reminder due-at fact is invalid: ${error.message}",
            cause = error,
        )
    },
    repeatCount = repeatCount.toIntExact("repeat_count"),
    firedCount = firedCount.toIntExact("fired_count"),
    done = done,
    intervalMinutes = intervalMinutes.toIntExact("interval_minutes"),
    recurrence = recurrence.toDomainRecurrence(),
    reference =
    ReminderReference(
        opaqueId = opaqueId,
        revision = revision,
        memoIdentity = memoIdentity,
        sourceSpan = MarkdownSourceSpan(startByte = sourceStart, endByte = sourceEnd),
        tokenFingerprint = tokenFingerprint,
        fingerprintOrdinal = fingerprintOrdinal,
        embeddedId = embeddedId,
    ),
    token = token,
)

private fun UInt.toIntExact(field: String): Int {
    if (this > Int.MAX_VALUE.toUInt()) {
        throw WorkspaceRenderBoundaryException(
            code = "invalid_reminder_$field",
            message = "Rust reminder $field exceeds Kotlin Int",
        )
    }
    return toInt()
}
