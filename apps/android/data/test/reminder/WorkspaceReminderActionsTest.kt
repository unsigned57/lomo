package com.lomo.data.reminder

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoVersionRepository
import com.lomo.domain.repository.ReminderCoordinator
import io.kotest.matchers.shouldBe
import org.koin.dsl.module

class WorkspaceReminderActionsTest : DataFunSpec() {
    init {
        test("a fire advances only the selected reminder and completion survives a restart") {
            val platform = FakeRestorableAlarmPlatform()
            workspaceTest(module { single<AlarmSchedulePort> { platform } }) { notes ->
                openLibrary(notes)
                val before = "保留前文 @2095-07-20-10:45x2#0123456789abcdef and tail"
                val note = saveNote(before)
                val reader = get<MemoQueryRepository>()
                val actions = get<ReminderCoordinator>()
                val marker = note.reminders.single()
                val id = marker.reference.opaqueId
                val firstAlarm = platform.registrations.values.single()
                firstAlarm.memoId shouldBe note.id
                firstAlarm.reminderId shouldBe id
                actions.recordFired(note.id, id)
                val next = checkNotNull(reader.getMemoById(note.id))
                next.content shouldBe "保留前文 @2095-07-20-10:45x2.1#0123456789abcdef and tail"
                next.reminders.single().firedCount shouldBe 1
                val secondAlarm = platform.registrations.values.single()
                (secondAlarm.triggerAtUtcMillis > firstAlarm.triggerAtUtcMillis) shouldBe true
                actions.markDone(note.id, secondAlarm.reminderId)
                platform.registrations shouldBe emptyMap()
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                val restored = checkNotNull(reader.getMemoById(note.id))
                restored.reminders.single().done shouldBe true
                restored.content.startsWith("保留前文 ") shouldBe true
                restored.content.endsWith(" and tail") shouldBe true
                val versions = get<MemoVersionRepository>().listMemoRevisions(restored, null, 10)
                versions.items.map { it.memoContent } shouldBe listOf(restored.content, next.content, before)
                actions.rebuildAll()
                platform.registrations shouldBe emptyMap()
            }
        }

        test("late actions cannot rewrite a deleted note or a different reminder") {
            val platform = FakeRestorableAlarmPlatform()
            workspaceTest(module { single<AlarmSchedulePort> { platform } }) { notes ->
                openLibrary(notes)
                val removed = saveNote("old @2095-07-26-07:15#0123456789abcdef")
                val live = saveNote("live @2095-07-27-08:20#1123456789abcdef")
                val reader = get<MemoQueryRepository>()
                val staleId = removed.reminders.single().reference.opaqueId
                get<MemoMutationRepository>().deleteMemo(
                    checkNotNull(reader.getMemoById(removed.id)),
                    MemoOperationId.mint(),
                )
                val actions = get<ReminderCoordinator>()
                actions.markDone(live.id, staleId)
                actions.recordFired(removed.id, staleId)
                val unchanged = checkNotNull(reader.getMemoById(live.id))
                unchanged.content shouldBe live.content
                unchanged.contentRevision shouldBe live.contentRevision
                platform.registrations.values.single().memoId shouldBe live.id
            }
        }
    }
}
