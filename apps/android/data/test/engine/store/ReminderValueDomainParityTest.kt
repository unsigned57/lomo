package com.lomo.data.engine.store

import com.lomo.data.engine.WorkspaceRenderBoundaryException
import com.lomo.data.reminder.toDomainRecurrence
import com.lomo.data.reminder.toNativeRecurrence
import com.lomo.data.reminder.toNativeSnoozeInterval
import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.Recurrence
import com.lomo.domain.model.ReminderInterval
import com.lomo.nativebridge.ReminderRecurrence
import com.lomo.nativebridge.ReminderSnoozeInterval
import com.lomo.nativebridge.WorkspaceReminderReference
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.time.LocalDateTime
import com.lomo.nativebridge.StoreMemoSummary as BridgeMemoSummary

class ReminderValueDomainParityTest : DataFunSpec() {
    init {
        test("given the recurrence wire enum when enumerated then domain names and order match") {
            ReminderRecurrence.entries.map { it.name } shouldContainExactly
                Recurrence.entries.map { it.name }
        }

        test("given each recurrence variant when mapped both ways then the mapping is total") {
            Recurrence.entries.forEach { domain ->
                domain.toNativeRecurrence().toDomainRecurrence() shouldBe domain
            }
            ReminderRecurrence.entries.forEach { wire ->
                wire.toDomainRecurrence() shouldBe Recurrence.valueOf(wire.name)
            }
        }

        test("given the snooze wire enum when enumerated then domain names and order match") {
            ReminderSnoozeInterval.entries.map { it.name } shouldContainExactly
                ReminderInterval.entries.map { it.name }
        }

        test("given each snooze option when mapped to wire and decoded from millis then it round-trips") {
            ReminderInterval.entries.forEach { domain ->
                domain.toNativeSnoozeInterval() shouldBe ReminderSnoozeInterval.valueOf(domain.name)
                ReminderInterval.fromMillis(domain.millis) shouldBe domain
            }
            ReminderInterval.DEFAULT shouldBe ReminderInterval.FIVE_MINUTES
            ReminderInterval.DEFAULT.millis shouldBe 5L * 60_000L
        }

        test("given an out-of-vocabulary stored interval when decoded then it throws explicitly") {
            shouldThrow<NoSuchElementException> {
                ReminderInterval.fromMillis(42L)
            }
        }

        test("given an out-of-vocabulary wire value when decoded then fromValue throws explicitly") {
            shouldThrow<NoSuchElementException> { ReminderRecurrence.fromValue(99) }
            shouldThrow<NoSuchElementException> { ReminderSnoozeInterval.fromValue(99) }
        }

        test("a corrupt reminder cannot enter a memo summary as an exhausted or negative reminder") {
            val valid = reminder("daily", ReminderRecurrence.DAILY)
            val damaged = listOf(
                valid.copy(repeatCount = UInt.MAX_VALUE) to "invalid_reminder_repeat_count",
                valid.copy(firedCount = UInt.MAX_VALUE) to "invalid_reminder_fired_count",
                valid.copy(intervalMinutes = UInt.MAX_VALUE) to "invalid_reminder_interval_minutes",
                valid.copy(dueAtLocal = "never") to "invalid_reminder_due_at",
            )
            for ((raw, code) in damaged) {
                shouldThrow<WorkspaceRenderBoundaryException> {
                    memoSummary(listOf(raw)).toStoreSummary()
                }.code shouldBe code
            }
            val limit = valid.copy(repeatCount = Int.MAX_VALUE.toUInt())
            memoSummary(listOf(limit)).toStoreSummary().reminders.single().repeatCount shouldBe Int.MAX_VALUE
        }

        test("given reminders per variant when the summary maps then facts are verbatim typed") {
            val summary =
                memoSummary(
                    reminders =
                    listOf(
                        reminder(opaqueId = "r-none", recurrence = ReminderRecurrence.NONE),
                        reminder(opaqueId = "r-daily", recurrence = ReminderRecurrence.DAILY),
                        reminder(opaqueId = "r-weekly", recurrence = ReminderRecurrence.WEEKLY),
                    ),
                )

            val markers = summary.toStoreSummary().reminders

            markers.map { it.recurrence } shouldContainExactly
                listOf(Recurrence.NONE, Recurrence.DAILY, Recurrence.WEEKLY)
            markers.forEach { marker ->
                marker.dueAtLocal shouldBe "2026-07-20-09:30"
                marker.dueAt shouldBe LocalDateTime.of(2026, 7, 20, 9, 30)
                marker.intervalMinutes shouldBe 15
                marker.repeatCount shouldBe 2
            }
        }
    }
}

private fun memoSummary(reminders: List<WorkspaceReminderReference>): BridgeMemoSummary = BridgeMemoSummary(
    backlinkCount = 0u,
    memoId = "memo-1",
    sourcePath = "2026-07-20_09:30:00_0.md",
    timePart = "09:30:00",
    fileFingerprint = "fp",
    updatedAtMs = 20L,
    createdAtMs = 10L,
    hasTodo = false,
    hasUrl = false,
    hasAttachment = false,
    isPinned = false,
    isTrashed = false,
    bodyPreview = "body",
    contentRevision = 1uL,
    rank = null,
    tags = emptyList(),
    imageUrls = emptyList(),
    reminders = reminders,
    isPending = false,
    charCount = 4L,
)

private fun reminder(opaqueId: String, recurrence: ReminderRecurrence): WorkspaceReminderReference =
    WorkspaceReminderReference(
        opaqueId = opaqueId,
        revision = "a".repeat(64),
        memoIdentity = "memo-1",
        sourceStart = 0uL,
        sourceEnd = 22uL,
        tokenFingerprint = "b".repeat(64),
        fingerprintOrdinal = 0u,
        embeddedId = null,
        token = "@2026-07-20-09:30x2i15",
        dueAtLocal = "2026-07-20-09:30",
        repeatCount = 2u,
        firedCount = 0u,
        done = false,
        intervalMinutes = 15u,
        recurrence = recurrence,
    )
