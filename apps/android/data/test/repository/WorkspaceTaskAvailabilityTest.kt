package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeEngineReadinessRepository
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoTaskRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.ToggleMemoCheckboxUseCase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

class WorkspaceTaskAvailabilityTest : DataFunSpec() {
    init {
        test("an opening library cannot publish an empty board before the first verified index") {
            workspaceTest { notes ->
                openLibrary(notes)
                saveNote("- [ ] indexed")
                val mount = FakeEngineReadinessRepository(EngineReadiness.Opening)
                mount.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                val board: MemoTaskRepository = StoreMemoTaskRepository(
                    session = get(),
                    writeLease = get(),
                    readiness = mount,
                    dispatcherProvider = DispatcherProvider(Dispatchers.Unconfined),
                )
                coroutineScope {
                    val result = async(start = CoroutineStart.UNDISPATCHED) { board.listTasks(limit = 2) }
                    result.isActive shouldBe true
                    mount.publish(EngineReadiness.Ready)
                    result.isActive shouldBe true
                    val revision = checkNotNull(mount.mount.value.authority).projectionRevision
                    mount.publishProjectionFreshness(ProjectionFreshness.Verified(revision + 1uL))
                    result.isActive shouldBe true
                    mount.publishProjectionFreshness(ProjectionFreshness.Verified(revision))
                    result.await().single().text shouldBe "indexed"
                }
            }
        }

        test("a preview click refreshes an open list and setting the same completion twice is idempotent") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("- [ ] milk")
                val reader = get<MemoQueryRepository>()
                val page = reader.getMainListPagingSource(MemoQuerySpec.fromFilter())
                val preview = page.loadPage(5).single()
                val card = ToggleMemoCheckboxUseCase(get())
                card(preview, MarkdownSourceSpan(2u, 5u))
                page.invalid shouldBe true
                val refreshed = reader.getMainListPagingSource(MemoQuerySpec.fromFilter()).loadPage(5).single()
                refreshed.content shouldBe "- [x] milk"
                val tasks = get<MemoTaskRepository>()
                val complete = tasks.listTasks().single()
                tasks.toggleTask(complete, done = true)
                reader.getMemoById(note.id)?.content shouldBe "- [x] milk"
            }
        }

        test("a pending, removed or unversioned card cannot change the persisted task") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("- [ ] milk")
                val toggle = ToggleMemoCheckboxUseCase(get())
                val invalid = listOf(
                    note.copy(isPending = true),
                    note.copy(isDeleted = true),
                    note.copy(contentRevision = null),
                    note.copy(fileFingerprint = null),
                )
                for (card in invalid) {
                    shouldThrow<IllegalArgumentException> { toggle(card, MarkdownSourceSpan(2u, 5u)) }
                }
                get<MemoQueryRepository>().getMemoById(note.id)?.content shouldBe "- [ ] milk"
            }
        }
    }
}
