package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeReminderCoordinator
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.MemoCreateAttempt
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoTrashRepository
import com.lomo.domain.repository.ReminderCoordinator
import com.lomo.domain.repository.StoragePreferencesRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.koin.dsl.module
import java.time.LocalDateTime
import java.time.ZoneId

private fun MemoQueryRepository.notesPage() = getMainListPagingSource(MemoQuerySpec.fromFilter("", MemoListFilter()))

private fun createAttempt(content: String) =
    MemoCreateAttempt(MemoOperationId.mint(), DraftId.mint(), content, 1_780_000_000_000L)

class WorkspaceWritesTest : DataFunSpec() {
    init {
        test("a pending list refreshes again when the note commits and retrying does not duplicate it") {
            workspaceTest { notes ->
                openLibrary(notes)
                val reader = get<MemoQueryRepository>()
                val writer = get<MemoMutationRepository>()
                val before = reader.notesPage()
                var pending = before
                val accepted = mutableListOf<String>()
                val attempt = createAttempt("just once")
                val saved = writer.saveMemo(attempt) { id ->
                    accepted += id
                    before.invalid shouldBe true
                    pending = reader.notesPage()
                    pending.invalid shouldBe false
                }
                accepted shouldBe listOf(saved.id)
                pending.invalid shouldBe true
                saved.isPending shouldBe false
                val durable = reader.notesPage()
                val retry = mutableListOf<String>()
                writer.saveMemo(attempt) { retry += it }.id shouldBe saved.id
                retry shouldBe listOf(saved.id)
                durable.invalid shouldBe false
                durable.loadPage(10).map { it.content } shouldBe listOf("just once")
            }
        }

        test("a failed attachment withdraws its pending note and refreshes the waiting reader") {
            workspaceTest { notes ->
                openLibrary(notes)
                val reader = get<MemoQueryRepository>()
                val before = reader.notesPage()
                var pending = before
                var accepted: String? = null
                shouldThrow<EngineCommandFailureException> {
                    get<MemoMutationRepository>().saveMemo(createAttempt("unavailable ![photo](gone.png)")) { id ->
                        accepted = id
                        pending = reader.notesPage()
                    }
                }
                pending.invalid shouldBe true
                reader.getMemoById(checkNotNull(accepted)) shouldBe null
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                reader.getMemoCount() shouldBe 0
            }
        }

        test("a failed acceptance callback cannot hide a committed note or suppress its alarm") {
            val alarms = FakeReminderCoordinator()
            workspaceTest(module { single<ReminderCoordinator> { alarms } }) { notes ->
                openLibrary(notes)
                val reader = get<MemoQueryRepository>()
                val attempt = createAttempt("meet @2031-07-12-10:45")
                var pending = reader.notesPage()
                val failure = IllegalStateException("screen closed")
                shouldThrow<IllegalStateException> {
                    get<MemoMutationRepository>().saveMemo(attempt) {
                        pending = reader.notesPage()
                        throw failure
                    }
                } shouldBe failure
                pending.invalid shouldBe true
                val note = reader.notesPage().loadPage(10).single()
                note.isPending shouldBe false
                note.content.contains("meet") shouldBe true
                alarms.syncForMemoCalls shouldBe listOf(note.id)
            }
        }

        test("pinning survives a restart and unpinning returns the unmodified note to date order") {
            workspaceTest { notes ->
                openLibrary(notes)
                val first = saveNote("older")
                val newest = saveNote("newer", 1_781_000_000_000L)
                val reader = get<MemoQueryRepository>()
                val writer = get<MemoMutationRepository>()
                val before = reader.notesPage()
                writer.setMemoPinned(first.id, true, MemoOperationId.mint())
                before.invalid shouldBe true
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                reader.notesPage().loadPage(10).map { it.id } shouldBe listOf(first.id, newest.id)
                reader.getMemoById(first.id)?.isPinned shouldBe true
                writer.setMemoPinned(first.id, false, MemoOperationId.mint())
                reader.notesPage().loadPage(10).map { it.content } shouldBe listOf("newer", "older")
            }
        }

        test("a missing edit version cannot delete a note or cancel its reminders") {
            val alarms = FakeReminderCoordinator()
            workspaceTest(module { single<ReminderCoordinator> { alarms } }) { notes ->
                openLibrary(notes)
                val note = saveNote("later @2031-07-12-10:45")
                val reader = get<MemoQueryRepository>()
                val before = reader.notesPage()
                for (invalid in listOf(note.copy(contentRevision = null), note.copy(fileFingerprint = ""))) {
                    val failure = shouldThrow<EngineCommandFailureException> {
                        get<MemoMutationRepository>().deleteMemo(invalid, MemoOperationId.mint())
                    }
                    failure.failure.category shouldBe EngineFailureCategory.CONFLICT
                }
                before.invalid shouldBe false
                alarms.cancelForMemoCalls shouldBe emptyList()
                reader.getMemoById(note.id)?.content shouldBe note.content
            }
        }

        test("deleting and restoring a reminder changes the trash list and only that note's alarms") {
            val alarms = FakeReminderCoordinator()
            workspaceTest(module { single<ReminderCoordinator> { alarms } }) { notes ->
                openLibrary(notes)
                val other = saveNote("other @2031-07-13-10:45")
                val note = saveNote("meeting @2031-07-12-10:45")
                val trash = get<MemoTrashRepository>()
                val before = trash.getDeletedMemosPagingSource()
                get<MemoMutationRepository>().deleteMemo(note, MemoOperationId.mint())
                before.invalid shouldBe true
                val removed = trash.getDeletedMemosPagingSource().loadPage(10).single()
                removed.id shouldBe note.id
                alarms.cancelForMemoCalls shouldBe listOf(note.id to setOf(note.reminders.single().reference.opaqueId))
                trash.restoreMemo(removed, MemoOperationId.mint())
                alarms.syncForMemoCalls shouldBe listOf(other.id, note.id, note.id)
                trash.getDeletedMemosPagingSource().loadPage(10) shouldBe emptyList()
                get<MemoQueryRepository>().getMemoById(note.id)?.content shouldBe note.content
            }
        }

        test("new journal files use the current filename and time formats") {
            workspaceTest { notes ->
                openLibrary(notes)
                val settings = get<StoragePreferencesRepository>()
                fun time(day: Int) = LocalDateTime.of(2026, 9, day, 8, 30, 41)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                settings.setStorageFilenameFormat("yyyy-MM-dd")
                settings.setStorageTimestampFormat("HH:mm:ss")
                saveNote("with seconds", time(10))
                settings.setStorageFilenameFormat("yyyy_MM_dd")
                settings.setStorageTimestampFormat("HH:mm")
                saveNote("to minutes", time(11))
                get<EngineReadinessRepository>().clearWorkspace()
                val files = notes.walkTopDown().filter { it.isFile && it.extension == "md" }.toList()
                val first = files.single { it.name == "2026-09-10.md" }.readText()
                val second = files.single { it.name == "2026_09_11.md" }.readText()
                first.contains("08:30:41") shouldBe true
                second.contains("08:30") shouldBe true
                second.contains("08:30:41") shouldBe false
            }
        }

        test("an external journal addition reaches a fresh list after refresh") {
            workspaceTest { notes ->
                openLibrary(notes)
                val reader = get<MemoQueryRepository>()
                val page = reader.notesPage()
                notes.resolve("2026_09_10.md").writeText("- 08:15:00\nfrom another editor\n")
                get<WorkspaceStateResolver>().refreshMemos()
                page.invalid shouldBe true
                reader.notesPage().loadPage(10).map { it.content } shouldBe listOf("from another editor")
            }
        }
    }
}
