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
import com.lomo.domain.model.markdown.MarkdownRenderBlock
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoTaskRepository
import com.lomo.domain.usecase.ToggleMemoCheckboxUseCase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.koin.core.Koin

class WorkspaceTasksTest : DataFunSpec() {
    init {
        test("the bounded task board prefers unfinished rows and ignores code examples") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("~~~md\n- [ ] example\n~~~\n\n- [x] done\n- [ ] next")
                val board = get<MemoTaskRepository>()
                board.listTasks().map { it.text to it.done } shouldBe listOf("done" to true, "next" to false)
                val task = board.listTasks(limit = 1).single()
                task.memoId shouldBe note.id
                task.lineIndex shouldBe 5
                task.text shouldBe "next"
                task.done shouldBe false
                task.sourcePath.endsWith(".md") shouldBe true
                shouldThrow<IllegalArgumentException> { board.listTasks(limit = 0) }
                shouldThrow<IllegalArgumentException> { board.listTasks(limit = -1) }
                board.toggleTask(task, done = true)
                get<EngineReadinessRepository>().clearWorkspace()
                board.listTasks(limit = 1) shouldBe emptyList()
                openLibrary(notes)
                body(note) shouldBe "~~~md\n- [ ] example\n~~~\n\n- [x] done\n- [x] next"
            }
        }

        test("a rendered click after non-ASCII text changes only the selected marker and survives restart") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("买菜 🍐\n\n- [ ] milk\n- [ ] tea")
                val action = get<MarkdownWorkspaceRepository>().lastCheckbox(note)
                ToggleMemoCheckboxUseCase(get())(note, action)
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                body(note) shouldBe "买菜 🍐\n\n- [ ] milk\n- [x] tea"
                get<MemoTaskRepository>().listTasks().map { it.text to it.done } shouldBe
                    listOf("milk" to false, "tea" to true)
            }
        }

        test("a marker-shaped fragment of example code cannot be toggled") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("~~~\n- [ ] example\n~~~")
                shouldThrow<EngineCommandFailureException> {
                    ToggleMemoCheckboxUseCase(get())(note, MarkdownSourceSpan(6u, 9u))
                }.failure.category shouldBe EngineFailureCategory.VALIDATION
                body(note) shouldBe note.content
            }
        }

        test("a stale task row cannot toggle the new task that took its place") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("- [ ] milk")
                val board = get<MemoTaskRepository>()
                val old = board.listTasks(limit = 1).single()
                replaceBody(note, "- [ ] rent")
                val failure = taskFailure { board.toggleTask(old, done = true) }
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                body(note) shouldBe "- [ ] rent"
                failure shouldBe EngineFailureCategory.CONFLICT
            }
        }

        test("a stale rendered span cannot toggle a replacement task at the same byte offset") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("- [ ] milk")
                val action = get<MarkdownWorkspaceRepository>().lastCheckbox(note)
                replaceBody(note, "- [ ] rent")
                val failure = taskFailure { ToggleMemoCheckboxUseCase(get())(note, action) }
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                body(note) shouldBe "- [ ] rent"
                failure shouldBe EngineFailureCategory.CONFLICT
            }
        }
    }
}

private fun MarkdownWorkspaceRepository.lastCheckbox(note: Memo): MarkdownSourceSpan {
    val list = renderMarkdown(note.content).blocks.filterIsInstance<MarkdownRenderBlock.ListBlock>().single()
    return checkNotNull(list.items.last().actionSpan)
}

private suspend fun Koin.body(note: Memo): String? = get<MemoQueryRepository>().getMemoById(note.id)?.content

private suspend fun Koin.replaceBody(note: Memo, body: String) {
    get<MemoMutationRepository>().updateMemo(
        MemoUpdateAttempt(MemoOperationId.mint(), DraftId.mint(), EditableMemoSnapshot.fromFullSnapshot(note), body),
    )
}

private suspend fun taskFailure(action: suspend () -> Unit): EngineFailureCategory? = try {
    action()
    null
} catch (error: EngineCommandFailureException) {
    error.failure.category
}
