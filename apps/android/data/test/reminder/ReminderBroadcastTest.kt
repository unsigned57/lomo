package com.lomo.data.reminder

import com.lomo.data.engine.store.StoreMemoSnapshot
import com.lomo.data.engine.store.StoreMemoSummary
import com.lomo.data.engine.store.StoreReadPort
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeEngineReadinessRepository
import com.lomo.data.testing.fakes.FakeReminderCoordinator
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.Recurrence
import com.lomo.domain.model.ReminderMarker
import com.lomo.domain.model.ReminderReference
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.ReminderCoordinator
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

class ReminderBroadcastTest : DataFunSpec() {
    private val marker =
        ReminderMarker(
            dueAtLocal = "2026-01-01-09:00",
            dueAt = java.time.LocalDateTime.of(2026, 1, 1, 9, 0),
            repeatCount = 1,
            firedCount = 0,
            done = false,
            intervalMinutes = 10,
            recurrence = Recurrence.NONE,
            reference = ReminderReference(
                opaqueId = "r1",
                revision = "fp",
                memoIdentity = "memo",
                sourceSpan = MarkdownSourceSpan(0u, 1u),
                tokenFingerprint = "tfp",
            ),
            token = "@2026-01-01-09:00",
        )
    private val summary = summary(isTrashed = false, isPending = false, reminders = listOf(marker))
    private val fired = mutableListOf<Pair<String, String>>()
    private val changes = mutableListOf<String>()
    private val titles = mutableListOf<String>()
    private val dismissed = mutableListOf<String?>()
    private val store = mockk<StoreReadPort>()
    private val notifications = mockk<ReminderNotifier>()
    private val engine = FakeEngineReadinessRepository(EngineReadiness.Opening)
    private var available = true
    private var rejectChange = false
    private var delivery: ReminderDelivery = ReminderDelivery.Delivered

    private val coldStart = object : EngineReadinessRepository by engine {
        override suspend fun requestEngineStart(): EngineReadiness {
            engine.publish(if (available) EngineReadiness.Ready else EngineReadiness.AwaitingWorkspaceSelection)
            return engine.readiness.value
        }
    }

    private val reminders = object : ReminderCoordinator by FakeReminderCoordinator() {
        override suspend fun recordFired(memoId: String, reminderId: String) {
            fired += memoId to reminderId
        }

        override suspend fun markDone(memoId: String, reminderId: String) = change("done", memoId, reminderId)
        override suspend fun snooze(memoId: String, reminderId: String) = change("snooze", memoId, reminderId)

        private fun change(action: String, memoId: String, reminderId: String) {
            check(engine.readiness.value == EngineReadiness.Ready && !rejectChange) { "write unavailable" }
            changes += "$action:$memoId:$reminderId"
        }
    }
    private val handler = ReminderBroadcastHandler(coldStart, store, reminders, notifications)

    private suspend fun broadcast(action: String, occurrence: String?) {
        val command = ReminderIntents.parseAction(action, occurrence) ?: return
        handler.handle(command, "memo", "r1")
    }

    init {
        beforeTest {
            every { notifications.showFor("memo", marker, "occ", any()) } answers {
                titles += lastArg<String>()
                delivery
            }
            every { notifications.cancel(any(), any()) } answers { dismissed += lastArg<String?>() }
        }

        test("a cold alarm posts the projected preview and only consumes a delivered occurrence") {
            every { store.getMemo("memo") } answers {
                check(engine.readiness.value == EngineReadiness.Ready)
                StoreMemoSnapshot(summary, "# private full Markdown")
            }
            delivery = ReminderDelivery.NotDelivered(ReminderDelivery.NotDelivered.Cause.NotificationsDisabled)
            broadcast(ReminderIntents.ACTION_FIRE, "occ")
            fired shouldBe emptyList()
            titles shouldBe listOf("body")

            delivery = ReminderDelivery.Delivered
            broadcast(ReminderIntents.ACTION_FIRE, "occ")
            fired shouldBe listOf("memo" to "r1")
            titles shouldBe listOf("body", "body")
            dismissed shouldBe emptyList()
        }

        test("missing, trashed, pending, completed and ambiguous reminders never produce notifications") {
            val rows = listOf(
                null,
                summary.copy(isTrashed = true),
                summary.copy(isPending = true),
                summary.copy(reminders = emptyList()),
                summary.copy(reminders = listOf(marker.copy(done = true))),
                summary.copy(reminders = listOf(marker.copy(firedCount = 1))),
                summary.copy(reminders = listOf(marker, marker)),
            )
            for (row in rows) {
                every { store.getMemo("memo") } returns row?.let { StoreMemoSnapshot(it, "private") }
                broadcast(ReminderIntents.ACTION_FIRE, "occ")
            }
            titles shouldBe emptyList()
            fired shouldBe emptyList()
        }

        test("a malformed alarm or unknown broadcast does not open the workspace") {
            broadcast(ReminderIntents.ACTION_FIRE, null)
            broadcast("unknown", "occ")
            engine.readiness.value shouldBe EngineReadiness.Opening
            dismissed shouldBe emptyList()
            titles shouldBe emptyList()
        }

        test("a legacy done action without a tag still dismisses its original notification") {
            broadcast(ReminderIntents.ACTION_DONE, null)
            changes shouldBe listOf("done:memo:r1")
            dismissed shouldBe listOf(null)
        }

        test("without a workspace, alarms and actions keep the occurrence pending and the notification visible") {
            available = false
            for (action in listOf(
                ReminderIntents.ACTION_FIRE,
                ReminderIntents.ACTION_DONE,
                ReminderIntents.ACTION_SNOOZE,
            )) {
                broadcast(action, "occ")
            }
            changes shouldBe emptyList()
            fired shouldBe emptyList()
            dismissed shouldBe emptyList()
        }

        for ((intent, action) in listOf(
            ReminderIntents.ACTION_DONE to "done",
            ReminderIntents.ACTION_SNOOZE to "snooze",
        )) {
            test("cold $action dismisses the matching notification only after the write succeeds") {
                rejectChange = true
                shouldThrow<IllegalStateException> { broadcast(intent, "occ") }
                dismissed shouldBe emptyList()
                rejectChange = false
                engine.publish(EngineReadiness.Opening)
                broadcast(intent, "occ")
                changes shouldBe listOf("$action:memo:r1")
                dismissed shouldBe listOf("occ")
            }
        }
    }

    private fun summary(
        isTrashed: Boolean,
        isPending: Boolean,
        reminders: List<ReminderMarker> = emptyList(),
    ): StoreMemoSummary = StoreMemoSummary(
        memoId = "memo",
        sourcePath = "1970_01_01.md",
        fileFingerprint = "fp",
        updatedAtMs = 1L,
        createdAtMs = 1L,
        hasTodo = false,
        hasUrl = false,
        hasAttachment = false,
        isPinned = false,
        isTrashed = isTrashed,
        bodyPreview = "body",
        contentRevision = 1L,
        reminders = reminders,
        isPending = isPending,
    )
}
