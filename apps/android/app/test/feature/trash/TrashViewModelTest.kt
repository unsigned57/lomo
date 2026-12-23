package com.lomo.app.feature.trash

import com.lomo.app.provider.MediaResolver
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.collectWhileSubscribed
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeMediaRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.app.testing.fakes.FakeMemoTrashRepository
import com.lomo.app.testing.fakes.testMemoUiMapper
import com.lomo.app.testing.present
import com.lomo.app.testing.screen
import com.lomo.app.testing.testAppConfig
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.repository.MemoTrashRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.MemoTrashUseCase
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class TrashViewModelTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()
    private val engine = FakeEngineReadinessRepository()
    private val store = FakeMemoStore()
    private val memo = collectionMemo("removed").copy(isDeleted = true)

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("trash rows disappear on loss of read access and come back on the same screen") {
            runTest {
                store.setDeletedMemos(listOf(memo))
                engine.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                val model = openTrash()
                val page = present(model.pagedUiMemos, dispatcher)
                runCurrent()
                page.size shouldBe 0
                engine.publishProjectionFreshness(ProjectionFreshness.Verified(0uL))
                runCurrent()
                page.snapshot().items.map { it.memo.id } shouldBe listOf("removed")
                engine.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                runCurrent()
                page.size shouldBe 0
            }
        }

        test("clearing trash removes every row without retaining individual animations") {
            runTest {
                store.setDeletedMemos(listOf(memo, collectionMemo("also-removed").copy(isDeleted = true)))
                val model = openTrash()
                model.clearTrash()
                runCurrent()
                store.currentDeletedMemos() shouldBe emptyList()
                model.deletingMemoIds.value shouldBe emptySet()
                model.errorMessage.value shouldBe null
            }
        }

        test("failed batch removal leaves the list and reports the rejection") {
            runTest {
                store.setDeletedMemos(listOf(memo))
                val rejecting = object : MemoTrashRepository by FakeMemoTrashRepository(store) {
                    override suspend fun clearTrash(operationId: MemoOperationId) = error("batch rejected")
                }
                val model = openTrash(rejecting)
                model.clearTrash()
                runCurrent()
                store.currentDeletedMemos() shouldBe listOf(memo)
                model.errorMessage.value shouldBe "Failed to clear trash: batch rejected"
            }
        }

        for (restore in listOf(true, false)) {
            val action = if (restore) "restore" else "delete permanently"
            test("$action keeps the exit marker until both commit and animation finish") {
                runTest {
                    store.setDeletedMemos(listOf(memo))
                    val finish = CompletableDeferred<Unit>()
                    val model = openTrash()
                    val restored = mutableListOf<String>()
                    if (restore) {
                        store.restoreMemoOverride = { finish.await() }
                        model.restoreMemo(memo, null) { restored += it.id }
                    } else {
                        store.deletePermanentlyOverride = { finish.await() }
                        model.deletePermanently(memo, null)
                    }
                    runCurrent()
                    restored shouldBe emptyList()
                    model.deletingMemoIds.value shouldBe setOf(memo.id)
                    finish.complete(Unit)
                    runCurrent()
                    restored shouldBe if (restore) listOf(memo.id) else emptyList()
                    model.deletingMemoIds.value shouldBe setOf(memo.id)
                    model.exitAnimationRegistry.markExitAnimationSettled(memo.id)
                    runCurrent()
                    model.deletingMemoIds.value shouldBe setOf(memo.id)
                    model.exitAnimationRegistry.updateSourceKeys(emptySet())
                    runCurrent()
                    model.deletingMemoIds.value shouldBe emptySet()
                }
            }
        }

        test("restore failure never focuses a memo that remains in trash") {
            runTest {
                store.setDeletedMemos(listOf(memo))
                store.restoreMemoOverride = { error("restore rejected") }
                val model = openTrash()
                var focused = false
                model.restoreMemo(memo, null) { focused = true }
                runCurrent()
                focused shouldBe false
                model.errorMessage.value shouldBe "Failed to restore memo: restore rejected"
                model.deletingMemoIds.value shouldBe emptySet()
                store.currentDeletedMemos() shouldBe listOf(memo)
            }
        }
    }

    private fun TestScope.openTrash(repository: MemoTrashRepository = FakeMemoTrashRepository(store)) = screen {
        TrashViewModel(
            diagnostics = FakeEngineDiagnosticsRecorder(),
            memoTrashUseCase = MemoTrashUseCase(repository),
            appConfigStateProvider = testAppConfig(engine),
            imageMapProvider = MediaResolver(FakeMediaRepository(), backgroundScope),
            memoUiMapper = testMemoUiMapper(dispatcherProvider = DispatcherProvider(dispatcher)),
        )
    }.also { collectWhileSubscribed(it.deletingMemoIds, it.uiState) }
}
