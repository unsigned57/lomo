package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoRevisionCursor
import com.lomo.domain.model.MemoRevisionLifecycleState
import com.lomo.domain.model.MemoRevisionPage
import com.lomo.domain.repository.MemoVersionRepository
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MainVersionHistoryCoordinatorTest : AppFunSpec() {
    private val note = testMemo(id = "memo")
    private val earlier = testRevision("old", "previous")
    private val current = testRevision("new", "current", isCurrent = true)
    private val history = MemoVersionRepository { _, _, _ ->
        MemoRevisionPage(listOf(current, earlier), null)
    }

    init {
        test("a reader can load older versions until the history ends") {
            val more = MemoRevisionCursor("older-page")
            val pages = mapOf(
                null to MemoRevisionPage(listOf(current), more),
                more to MemoRevisionPage(listOf(earlier), null),
            )
            val sheet = MainVersionHistoryCoordinator(
                MemoVersionRepository { _, cursor, _ -> pages.getValue(cursor) },
            ) { _, _, _ -> error("unexpected restore") }
            sheet.load(note)
            sheet.loaded.versions.map(MemoRevision::memoContent) shouldBe listOf("current")
            sheet.loaded.hasMore shouldBe true
            sheet.loadMore()
            sheet.loaded.versions.map(MemoRevision::memoContent) shouldBe listOf("current", "previous")
            sheet.loaded.hasMore shouldBe false
        }

        test("two taps during a restore produce one durable edit") {
            runTest {
                val gate = CompletableDeferred<Unit>()
                val writes = mutableListOf<String>()
                val sheet = MainVersionHistoryCoordinator(history) { _, revision, _ ->
                    gate.await()
                    writes += revision.memoContent
                }
                sheet.load(note)
                val first = async { sheet.restore(note, earlier) }
                runCurrent()
                sheet.loaded.restoringRevisionId shouldBe earlier.revisionId
                val second = async { sheet.restore(note, earlier) }
                runCurrent()
                gate.complete(Unit)
                first.await()
                second.await()
                writes shouldBe listOf("previous")
                sheet.state.value shouldBe MainVersionHistoryState.Hidden
            }
        }

        test("current or unrelated versions cannot overwrite this note") {
            val sheet = MainVersionHistoryCoordinator(history) { _, _, _ -> error("unexpected restore") }
            sheet.load(note)
            sheet.restore(note, current)
            sheet.restore(testMemo("other"), earlier)
            sheet.restore(note, testRevision("unknown", "another note"))
            sheet.loaded.versions shouldBe listOf(current, earlier)
        }

        test("a late page cannot reopen a dismissed sheet or replace another note") {
            runTest {
                val pending = CompletableDeferred<MemoRevisionPage>()
                val sheet = MainVersionHistoryCoordinator(
                    MemoVersionRepository { memo, _, _ ->
                        if (memo.id == note.id) pending.await() else MemoRevisionPage(listOf(current), null)
                    },
                ) { _, _, _ -> error("unexpected restore") }
                val initial = async { sheet.load(note) }
                runCurrent()
                sheet.hide()
                val next = testMemo("next")
                sheet.load(next)
                pending.complete(MemoRevisionPage(listOf(earlier), null))
                initial.await()
                sheet.loaded.memo shouldBe next
                sheet.loaded.versions shouldBe listOf(current)
            }
        }

        test("deep history keeps only the last hundred visible revisions") {
            val historyPages = (0 until 6).associate { page ->
                val items = (0 until 20).map { index ->
                    val id = page * 20 + index
                    testRevision("rev-$id", "body-$id")
                }
                val from = if (page == 0) null else MemoRevisionCursor("page-$page")
                val next = if (page == 5) null else MemoRevisionCursor("page-${page + 1}")
                from to MemoRevisionPage(items, next)
            }
            val sheet = MainVersionHistoryCoordinator(
                MemoVersionRepository { _, cursor, _ -> historyPages.getValue(cursor) },
            ) { _, _, _ -> error("unexpected restore") }
            sheet.load(note)
            repeat(5) { sheet.loadMore() }
            sheet.loaded.versions.map { it.memoContent } shouldBe (20..119).map { "body-$it" }
        }
    }

    private val MainVersionHistoryCoordinator.loaded: MainVersionHistoryState.Loaded
        get() = state.value as MainVersionHistoryState.Loaded
}

private fun testMemo(id: String): Memo = Memo(
    id = id,
    timestamp = 1L,
    updatedAt = 1L,
    content = "current",
    rawContent = "- 09:00 current",
    dateKey = "2026_03_27",
)

private fun testRevision(id: String, content: String, isCurrent: Boolean = false): MemoRevision = MemoRevision(
    revisionId = id,
    memoId = "memo",
    createdAt = id.removePrefix("r").toLongOrNull() ?: 1L,
    lifecycleState = MemoRevisionLifecycleState.ACTIVE,
    memoContent = content,
    isCurrent = isCurrent,
)
