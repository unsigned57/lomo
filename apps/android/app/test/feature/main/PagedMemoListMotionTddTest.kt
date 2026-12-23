package com.lomo.app.feature.main

import androidx.paging.compose.LazyPagingItems
import com.lomo.ui.component.common.ExitAnimationRegistry
import com.lomo.ui.component.common.resolveExitRenderList
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

class PagedMemoListMotionTddTest :
    FunSpec({
        test("render keys for a loaded window stay O(loaded) and placeholders stay formulaic") {
            val window =
                memoListRenderKeyWindow(
                    startIndex = 300,
                    windowItemKeys = listOf("a", "b"),
                )

            window.keys.size shouldBe 2
            window.keyAt(300) shouldBe "a"
            window.keyAt(301) shouldBe "b"
            window.keyAt(0) shouldBe "paging-placeholder-0"
            window.keyAt(500) shouldBe "paging-placeholder-500"
        }

        test("duplicate ids in the loaded window are unique without scanning placeholders") {
            val window =
                memoListRenderKeyWindow(
                    startIndex = 10,
                    windowItemKeys = listOf("a", "b", "a"),
                )

            window.keys.size shouldBe 3
            window.keys.toSet().size shouldBe 3
            window.keyAt(10) shouldBe "a"
            (window.keyAt(12) == "a") shouldBe false
        }

        test("materialized scrollbar clamp is placeholders before plus loaded size") {
            materializedMemoListItemCount(placeholdersBefore = 300, loadedCount = 60) shouldBe 360
            materializedMemoListItemCount(placeholdersBefore = 0, loadedCount = 20) shouldBe 20
        }

        test("memoListItemAt retrieves from loaded window or peeks from paging items") {
            val pagedMemos = mockk<LazyPagingItems<MemoUiModel>>()
            val item1 = MemoUiModel(
                memo = com.lomo.domain.model.Memo(
                    id = "1",
                    content = "body",
                    rawContent = "body",
                    timestamp = 1000L,
                    dateKey = "2026_06_27",
                ),
                processedContent = "body",
                renderDocument = com.lomo.app.testing.fakes.emptyRenderDocument(),
                tags = persistentListOf(),
            )
            val visiblePagedMemos = listOf(item1).toImmutableList()

            // 1. Within loaded window
            memoListItemAt(
                index = 10,
                visiblePagedMemoStartIndex = 10,
                visiblePagedMemos = visiblePagedMemos,
                pagedMemos = pagedMemos,
            ) shouldBe item1

            // 2. Peek fallback (exactly 2 stubbings used)
            every { pagedMemos.itemCount } returns 20
            every { pagedMemos.peek(5) } returns item1
            memoListItemAt(
                index = 5,
                visiblePagedMemoStartIndex = 10,
                visiblePagedMemos = visiblePagedMemos,
                pagedMemos = pagedMemos,
            ) shouldBe item1
        }

        test("memoListItemKey returns memo id or placeholder key") {
            val pagedMemos = mockk<LazyPagingItems<MemoUiModel>>()
            val item1 = MemoUiModel(
                memo = com.lomo.domain.model.Memo(
                    id = "my-memo-id",
                    content = "body",
                    rawContent = "body",
                    timestamp = 1000L,
                    dateKey = "2026_06_27",
                ),
                processedContent = "body",
                renderDocument = com.lomo.app.testing.fakes.emptyRenderDocument(),
                tags = persistentListOf(),
            )
            val visiblePagedMemos = listOf(item1).toImmutableList()

            // 1. Within loaded window
            memoListItemKey(
                index = 10,
                visiblePagedMemoStartIndex = 10,
                visiblePagedMemos = visiblePagedMemos,
                pagedMemos = pagedMemos,
            ) shouldBe "my-memo-id"

            // 2. Beyond itemCount / Placeholder fallback (exactly 1 stubbing used)
            every { pagedMemos.itemCount } returns 5
            memoListItemKey(
                index = 8,
                visiblePagedMemoStartIndex = 10,
                visiblePagedMemos = visiblePagedMemos,
                pagedMemos = pagedMemos,
            ) shouldBe "paging-placeholder-8"
        }

        test(
            "given an exiting item with a stale anchor when its anchor is updated then it is placed after the new anchor",
        ) {
            val registry = ExitAnimationRegistry<String>()
            registry.beginExit(
                id = "item_3",
                item = "item_3",
                anchoredAfterKey = "stale_anchor",
            )

            // 1. Initially, item_3 is still in the active items list [item_1, item_2, item_3]
            val allItems = listOf("item_1", "item_2", "item_3")

            // Simulating the collect loop in LaunchedEffect:
            val indexMap = allItems.mapIndexed { idx, item -> item to idx }.toMap()
            registry.entries.value.forEach { (id, entry) ->
                val index = indexMap[id]
                if (index != null) {
                    val expectedAnchor = if (index > 0) allItems[index - 1] else null
                    if (entry.anchoredAfterKey != expectedAnchor) {
                        registry.beginExit(
                            id = id,
                            item = entry.item,
                            anchoredAfterKey = expectedAnchor,
                        )
                    }
                }
            }

            // Verify the anchor is dynamically corrected to the predecessor
            registry.entries.value["item_3"]!!.anchoredAfterKey shouldBe "item_2"

            // 2. Now item_3 is removed from the active items list (due to deletion)
            // allItems becomes [item_1, item_2]
            val newAllItems = listOf("item_1", "item_2")

            // Resolve the render list
            val renderList = resolveExitRenderList(
                allItems = newAllItems,
                itemKey = { it },
                activeExits = registry.entries.value,
            )

            // renderList should have size 3, and item_3 must be placed exactly after item_2
            renderList.map { it.item } shouldBe listOf("item_1", "item_2", "item_3")
        }
    })
