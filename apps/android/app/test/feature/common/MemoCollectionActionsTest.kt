package com.lomo.app.feature.common

import android.net.Uri
import com.lomo.app.feature.memo.MemoEditorSubmissionId
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.app.testing.fakes.FakeMediaRepository
import com.lomo.app.testing.fakes.FakeMemoMutationRepository
import com.lomo.app.testing.verifiedEditSession
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.MemoUpdateAttempt
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoMutationRepository
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MemoCollectionActionsTest : AppFunSpec() {
    private val fixture = MemoCollectionFixture()
    private val memo = collectionMemo("memo", "- [ ] task")

    init {
        test("failure to display a row leaves it in place and never starts its removal") {
            runTest {
                val actions = MemoCollectionActions(FakeEngineDiagnosticsRecorder(), backgroundScope) {
                    error("markdown render error")
                }
                var removed = false
                actions.removeRow(memo, null, "Failed to delete memo") { _, _ -> removed = true }
                runCurrent()
                removed shouldBe false
                actions.exitAnimationRegistry.entries.value.isEmpty() shouldBe true
                actions.errorMessage.value shouldBe "Failed to delete memo: markdown render error"
            }
        }

        test("delete failure rolls back the exit, dismissing the error allows a successful retry") {
            runTest {
                fixture.store.setActiveMemos(listOf(memo))
                fixture.store.deleteMemoFailure = IllegalStateException("delete failed")
                val list = collection()
                list.deleteMemo(memo, null)
                runCurrent()
                list.actions.errorMessage.value shouldBe "Failed to delete memo: delete failed"
                list.actions.exitAnimationRegistry.entries.value.isEmpty() shouldBe true
                fixture.store.currentActiveMemos() shouldBe listOf(memo)
                list.actions.clearError()
                fixture.store.deleteMemoFailure = null
                list.deleteMemo(memo, null)
                runCurrent()
                list.actions.errorMessage.value shouldBe null
                fixture.store.currentActiveMemos() shouldBe emptyList()
                fixture.store.currentDeletedMemos() shouldBe listOf(memo.copy(isDeleted = true))
            }
        }

        test("a rejected checkbox edit preserves the row and reports the problem") {
            runTest {
                fixture.store.setActiveMemos(listOf(memo))
                fixture.tasks.onToggle = { error("database lock") }
                val list = collection()
                list.toggleTodo(memo, MarkdownSourceSpan(2u, 5u))
                runCurrent()
                fixture.store.currentActiveMemos().single() shouldBe memo
                list.actions.errorMessage.value shouldBe "Failed to update todo: database lock"
            }
        }

        test("editor acknowledgement waits for a durable write and reports a rejected edit") {
            runTest {
                fixture.store.setActiveMemos(listOf(memo))
                val gate = CompletableDeferred<Unit>()
                val writes = FakeMemoMutationRepository(fixture.store)
                val delayed = object : MemoMutationRepository by writes {
                    override suspend fun updateMemo(attempt: MemoUpdateAttempt) {
                        gate.await()
                        writes.updateMemo(attempt)
                    }
                }
                val list = collection(mutations = delayed)
                val result = async {
                    list.submitMemoUpdate(MemoEditorSubmissionId(20L), memo.verifiedEditSession(), "committed")
                }
                runCurrent()
                result.isCompleted shouldBe false
                fixture.store.currentActiveMemos() shouldBe listOf(memo)
                gate.complete(Unit)
                result.await() shouldBe true
                val saved = fixture.store.currentActiveMemos().single()
                saved.content shouldBe "committed"
                fixture.store.updateMemoFailure = IllegalStateException("update failed")
                list.submitMemoUpdate(
                    MemoEditorSubmissionId(21L),
                    saved.verifiedEditSession(),
                    "rejected",
                ) shouldBe false
                fixture.store.currentActiveMemos().single() shouldBe saved
                list.actions.errorMessage.value shouldBe "Failed to update memo: update failed"
            }
        }

        test("image import preserves order and keeps the completed part of a failed selection") {
            runTest {
                val lease = DraftId("editor-draft")
                val inventory = FakeMediaRepository()
                val media = object : MediaRepository by inventory {
                    override suspend fun importImage(source: StorageLocation, draftId: DraftId): StorageLocation {
                        check(draftId == lease)
                        return when (source.raw) {
                            "content://photos/one" -> StorageLocation("images/a.png")
                            "content://photos/two" -> StorageLocation("images/b.png")
                            else -> error("cache sync failed")
                        }
                    }
                }
                val list = collection(media = media)
                fun uri(name: String): Uri {
                    val value = mockk<Uri>()
                    every { value.toString() } returns "content://photos/$name"
                    return value
                }
                val saved = mutableListOf<List<String>>()
                var failures = 0
                val first = uri("one")
                val second = uri("two")
                list.saveImages(listOf(first, second), lease, saved::add) { failures++ }
                runCurrent()
                saved shouldBe listOf(listOf("images/a.png", "images/b.png"))
                failures shouldBe 0
                list.actions.errorMessage.value shouldBe null
                list.saveImages(listOf(second, uri("missing"), first), lease, saved::add) { failures++ }
                runCurrent()
                saved shouldBe listOf(listOf("images/a.png", "images/b.png"), listOf("images/b.png"))
                inventory.inventoryScans shouldBe 0
                failures shouldBe 1
                list.actions.errorMessage.value shouldBe "Failed to save image: cache sync failed"
            }
        }
    }

    private fun TestScope.collection(
        mutations: MemoMutationRepository = FakeMemoMutationRepository(fixture.store),
        media: MediaRepository = FakeMediaRepository(),
    ) = EditableMemoCollection(
        fixture.start(this, StandardTestDispatcher(testScheduler)) {
            single<MemoMutationRepository> { mutations }
            single<MediaRepository> { media }
        }.get(),
        backgroundScope,
    )
}
