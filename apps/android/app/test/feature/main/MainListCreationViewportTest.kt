package com.lomo.app.feature.main

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.paging.compose.LazyPagingItems
import com.lomo.app.testing.fakes.emptyRenderDocument
import com.lomo.domain.model.Memo
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MainListCreationViewportTest :
    FunSpec({
        test(
            "given a zero height held row below pinned memos then entry starts with the requested placement without waiting for its own layout",
        ) {
            runTest {
                val fixture = CreationViewportFixture("pinned")
                val result = async(BroadcastFrameClock()) {
                    fixture.state.positionCreatedMemoForEnter(fixture.paging("created", rank = 4), "created", 4)
                }
                runCurrent()
                result.isCompleted shouldBe true
                result.await() shouldBe true
            }
        }
        test(
            "given paging has the committed head and the list is at top then entry does not wait for the previous layout to measure it",
        ) {
            runTest {
                val fixture = CreationViewportFixture("previous")
                val result = async(BroadcastFrameClock()) {
                    fixture.state.positionCreatedMemoForEnter(fixture.paging("created"), "created", 0)
                }
                runCurrent()
                result.isCompleted shouldBe true
                result.await() shouldBe true
            }
        }
        test("given the exact held row already at top then entry acknowledgement needs no additional frame") {
            runTest {
                val fixture = CreationViewportFixture("created")
                val result = async(BroadcastFrameClock()) {
                    fixture.state.positionCreatedMemoForEnter(fixture.paging("created"), "created", 0)
                }
                runCurrent()
                result.isCompleted shouldBe true
                result.await() shouldBe true
            }
        }
        test("given a viewport still below top then entry waits for its actual layout acknowledgement") {
            runTest {
                val fixture = CreationViewportFixture("created", initiallyReady = false)
                val result = async(BroadcastFrameClock()) {
                    fixture.state.positionCreatedMemoForEnter(fixture.paging("created"), "created", 0)
                }
                runCurrent()
                result.isCompleted shouldBe false
                fixture.ready.value = true
                Snapshot.sendApplyNotifications()
                runCurrent()
                result.isCompleted shouldBe true
                result.await() shouldBe true
            }
        }
        test("given a different paging row then a ready viewport must not reveal it as the committed identity") {
            runTest {
                val fixture = CreationViewportFixture("created")
                val result = async(BroadcastFrameClock()) {
                    fixture.state.positionCreatedMemoForEnter(fixture.paging("other"), "created", 0)
                }
                runCurrent()
                result.isCompleted shouldBe true
                result.await() shouldBe false
            }
        }
    })

private class CreationViewportFixture(key: String, initiallyReady: Boolean = true) {
    val ready = mutableStateOf(initiallyReady)
    val state = mockk<LazyListState>()

    init {
        every { state.layoutInfo } answers { if (ready.value) layout(key, 0) else layout("old", 1) }
        every { state.canScrollBackward } answers { !ready.value }
        every { state.isScrollInProgress } returns false
        every { state.firstVisibleItemIndex } returns 0
        every { state.firstVisibleItemScrollOffset } returns 0
        justRun { state.requestScrollToItem(any(), any()) }
    }

    private fun layout(key: String, index: Int): LazyListLayoutInfo {
        val item = mockk<LazyListItemInfo>()
        every { item.key } returns key
        every { item.index } returns index
        every { item.size } returns 0 // The committed row is deliberately held before entry.
        val info = mockk<LazyListLayoutInfo>()
        every { info.visibleItemsInfo } returns listOf(item)
        return info
    }
    fun paging(id: String, rank: Int = 0): LazyPagingItems<MemoUiModel> {
        val model = MemoUiModel(
            memo = Memo(id = id, timestamp = 1L, content = "memo", rawContent = "memo", dateKey = "2026_11_01"),
            processedContent = "memo",
            renderDocument = emptyRenderDocument("memo"),
            tags = persistentListOf(),
            imageUrls = persistentListOf(),
            reminders = persistentListOf(),
            shouldShowExpand = false,
            collapsedSummary = "",
        )
        val items = mockk<LazyPagingItems<MemoUiModel>>()
        every { items.itemCount } returns rank + 1
        every { items.peek(rank) } returns model
        return items
    }
}
