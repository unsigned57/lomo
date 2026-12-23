package com.lomo.ui.component.card

import com.lomo.domain.model.Recurrence
import com.lomo.domain.model.ReminderMarker
import com.lomo.domain.model.ReminderReference
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class ReminderDisplayFormatterTest : UiComponentsFunSpec() {
    private fun marker(dueAt: java.time.LocalDateTime, repeatCount: Int, firedCount: Int, done: Boolean) =
        ReminderMarker(
            dueAtLocal = dueAt.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd-HH:mm")),
            dueAt = dueAt,
            repeatCount = repeatCount,
            firedCount = firedCount,
            done = done,
            intervalMinutes = 10,
            recurrence = Recurrence.NONE,
            reference = ReminderReference(
                opaqueId = "r1",
                revision = "a".repeat(64),
                memoIdentity = "memo",
                sourceSpan = MarkdownSourceSpan(0uL, 1uL),
                tokenFingerprint = "b".repeat(64),
            ),
            token = "@token",
        )

    init {
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        val baseTime = LocalDateTime.of(2026, 5, 22, 17, 30)

        test("given an active reminder with a single alarm when formatted then it returns formatted date-time only") {
            val reminder = marker(dueAt = baseTime, repeatCount = 1, firedCount = 0, done = false)

            val display = ReminderDisplayFormatter.format(reminder, formatter, "done")
            display shouldBe "2026-05-22 17:30"
        }

        test("given an active repeating reminder that has not fired when formatted then it includes repeat suffix") {
            val reminder = marker(dueAt = baseTime, repeatCount = 3, firedCount = 0, done = false)

            val display = ReminderDisplayFormatter.format(reminder, formatter, "done")
            display shouldBe "2026-05-22 17:30 x3"
        }

        test(
            "given an active repeating reminder that has partially fired when formatted then it includes repeat suffix and fire fraction",
        ) {
            val reminder = marker(dueAt = baseTime, repeatCount = 3, firedCount = 1, done = false)

            val display = ReminderDisplayFormatter.format(reminder, formatter, "done")
            display shouldBe "2026-05-22 17:30 x3 (1/3)"
        }

        test("given an exhausted reminder when formatted then it appends the done status suffix") {
            val reminder = marker(dueAt = baseTime, repeatCount = 1, firedCount = 1, done = false)

            val display = ReminderDisplayFormatter.format(reminder, formatter, "done")
            display shouldBe "2026-05-22 17:30 (done)"
        }
    }
}
