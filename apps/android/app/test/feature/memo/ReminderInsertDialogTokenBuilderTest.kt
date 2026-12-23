package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.Recurrence
import com.lomo.domain.repository.ReminderTokenFactory
import io.kotest.matchers.shouldBe
import java.time.LocalDate
import java.time.LocalDateTime

class ReminderInsertDialogTokenBuilderTest : AppFunSpec() {
    init {
        test("given repeat interval and daily recurrence when building token then owner factory is used") {
            val factory =
                RecordingReminderTokenFactory(
                    result = "@2026-05-22-17:51x5i15rd",
                )
            val token =
                buildReminderToken(
                    date = LocalDate.of(2026, 5, 22),
                    hour = 17,
                    minute = 51,
                    repeatCount = 5,
                    intervalMinutes = 15,
                    recurrence = Recurrence.DAILY,
                    tokenFactory = factory,
                )

            token shouldBe "@2026-05-22-17:51x5i15rd"
            factory.lastDueAt shouldBe LocalDateTime.of(2026, 5, 22, 17, 51)
            factory.lastRepeatCount shouldBe 5
            factory.lastIntervalMinutes shouldBe 15
            factory.lastRecurrence shouldBe Recurrence.DAILY
        }

        test("given one-shot weekly recurrence when building token then factory receives weekly fields") {
            val factory =
                RecordingReminderTokenFactory(
                    result = "@2026-05-22-17:51rw",
                )
            val token =
                buildReminderToken(
                    date = LocalDate.of(2026, 5, 22),
                    hour = 17,
                    minute = 51,
                    repeatCount = 1,
                    intervalMinutes = 30,
                    recurrence = Recurrence.WEEKLY,
                    tokenFactory = factory,
                )

            token shouldBe "@2026-05-22-17:51rw"
            factory.lastRecurrence shouldBe Recurrence.WEEKLY
            factory.lastRepeatCount shouldBe 1
        }
    }
}

private class RecordingReminderTokenFactory(private val result: String) : ReminderTokenFactory {
    override val defaultIntervalMinutes: Int = 10

    var lastDueAt: LocalDateTime? = null
    var lastRepeatCount: Int? = null
    var lastIntervalMinutes: Int? = null
    var lastRecurrence: Recurrence? = null

    override fun buildInsertToken(
        dueAt: LocalDateTime,
        repeatCount: Int,
        intervalMinutes: Int,
        recurrence: Recurrence,
    ): String {
        lastDueAt = dueAt
        lastRepeatCount = repeatCount
        lastIntervalMinutes = intervalMinutes
        lastRecurrence = recurrence
        return result
    }

    override fun dueAt(token: String): LocalDateTime = error("due-date projection is not used by token construction")
}
