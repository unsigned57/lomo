package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EditableMemoSnapshot
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoUpdateAttempt
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoTrashRepository
import com.lomo.domain.repository.MemoVersionRepository
import io.kotest.matchers.shouldBe
import org.koin.core.Koin
import java.io.File

class WorkspaceRestoresTest : DataFunSpec() {
    init {
        test("an old history page cannot overwrite an edit saved after the page opened") {
            workspaceTest { notes ->
                openLibrary(notes)
                val first = saveNote("blue")
                val second = change(first, "red")
                val history = get<MemoVersionRepository>().listMemoRevisions(second, null, 5)
                val original = history.items.single { it.memoContent == "blue" }
                change(second, "green")

                val failure = restoreFailure {
                    get<MemoMutationRepository>().restoreMemoRevision(second, original, MemoOperationId.mint())
                }
                reopen(notes)
                get<MemoQueryRepository>().getMemoById(first.id)?.content shouldBe "green"
                failure shouldBe EngineFailureCategory.CONFLICT
            }
        }

        test("an old trash view cannot restore a later deletion of the same memo") {
            workspaceTest { notes ->
                openLibrary(notes)
                val old = deleteTwice()
                val failure = restoreFailure {
                    get<MemoTrashRepository>().restoreMemo(old, MemoOperationId.mint())
                }
                reopen(notes)
                get<MemoQueryRepository>().getMemoCount() shouldBe 0
                deletedNote().content shouldBe "second deletion"
                failure shouldBe EngineFailureCategory.CONFLICT
            }
        }

        test("a stale permanent delete cannot destroy the newer version in trash") {
            workspaceTest { notes ->
                openLibrary(notes)
                val old = deleteTwice()
                val failure = restoreFailure {
                    get<MemoTrashRepository>().deletePermanently(old, MemoOperationId.mint())
                }
                reopen(notes)
                val remaining = get<MemoTrashRepository>().getDeletedMemosPagingSource().loadPage(5)
                remaining.map { it.content } shouldBe listOf("second deletion")
                failure shouldBe EngineFailureCategory.CONFLICT
            }
        }

        test("an editor from a previous revision cannot overwrite a note reverted to the same text") {
            workspaceTest { notes ->
                openLibrary(notes)
                val first = saveNote("first")
                val current = change(change(first, "intermediate"), "first")
                current.fileFingerprint shouldBe first.fileFingerprint
                val failure = restoreFailure { change(first, "stale edit") }
                reopen(notes)
                get<MemoQueryRepository>().getMemoById(first.id)?.content shouldBe "first"
                failure shouldBe EngineFailureCategory.CONFLICT
            }
        }

        test("a delete from a previous revision cannot trash a note reverted to the same text") {
            workspaceTest { notes ->
                openLibrary(notes)
                val first = saveNote("first")
                change(change(first, "intermediate"), "first")
                val failure = restoreFailure {
                    get<MemoMutationRepository>().deleteMemo(first, MemoOperationId.mint())
                }
                reopen(notes)
                get<MemoQueryRepository>().getMemoById(first.id)?.content shouldBe "first"
                failure shouldBe EngineFailureCategory.CONFLICT
            }
        }

        test("retrying a completed restore returns its receipt without undoing a later edit") {
            workspaceTest { notes ->
                openLibrary(notes)
                val writer = get<MemoMutationRepository>()
                val first = saveNote("first")
                writer.deleteMemo(first, MemoOperationId.mint())
                val removed = deletedNote()
                val op = MemoOperationId.mint()
                val trash = get<MemoTrashRepository>()
                trash.restoreMemo(removed, op)
                val restored = checkNotNull(get<MemoQueryRepository>().getMemoById(first.id))
                change(restored, "later edit")
                trash.restoreMemo(removed, op)
                reopen(notes)
                get<MemoQueryRepository>().getMemoById(first.id)?.content shouldBe "later edit"
            }
        }
    }
}

private suspend fun Koin.deleteTwice(): Memo {
    val first = saveNote("first deletion")
    val writer = get<MemoMutationRepository>()
    writer.deleteMemo(first, MemoOperationId.mint())
    val old = deletedNote()
    get<MemoTrashRepository>().restoreMemo(old, MemoOperationId.mint())
    val restored = checkNotNull(get<MemoQueryRepository>().getMemoById(first.id))
    val edited = change(restored, "second deletion")
    writer.deleteMemo(edited, MemoOperationId.mint())
    deletedNote().content shouldBe "second deletion"
    return old
}

private suspend fun Koin.change(note: Memo, content: String): Memo {
    get<MemoMutationRepository>().updateMemo(
        MemoUpdateAttempt(MemoOperationId.mint(), DraftId.mint(), EditableMemoSnapshot.fromFullSnapshot(note), content),
    )
    return checkNotNull(get<MemoQueryRepository>().getMemoById(note.id))
}

private suspend fun Koin.deletedNote(): Memo = get<MemoTrashRepository>().getDeletedMemosPagingSource().loadPage(
    5,
).single()

private suspend fun Koin.reopen(notes: File) {
    get<EngineReadinessRepository>().clearWorkspace()
    openLibrary(notes)
}

private suspend fun restoreFailure(action: suspend () -> Unit): EngineFailureCategory? = try {
    action()
    null
} catch (failure: EngineCommandFailureException) {
    failure.failure.category
}
