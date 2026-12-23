package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.app.testing.fakes.testMemoUiMapper
import com.lomo.domain.model.Memo
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger

class MemoUiMapperCacheGovernanceTest : AppFunSpec() {
    init {
        test("switching between lists reuses recently rendered notes") {
            runTest {
                val renders = AtomicInteger()
                val mapper = testMemoUiMapper(FakeMarkdownWorkspaceRepository(onRender = { renders.incrementAndGet() }))
                val recent = listOf(memo("a"), memo("b"))
                mapper.mapToUiModels(recent, null, null, MediaLocations())
                mapper.mapToUiModels(listOf(memo("c")), null, null, MediaLocations())
                val again = mapper.mapToUiModels(recent, null, null, MediaLocations())
                again.map { it.memo.id } shouldBe listOf("a", "b")
                renders.get() shouldBe 3
            }
        }

        test("a long scroll cannot retain all rendered bodies beyond the 512 row budget") {
            runTest {
                val renders = AtomicInteger()
                val mapper = testMemoUiMapper(FakeMarkdownWorkspaceRepository(onRender = { renders.incrementAndGet() }))
                val memos = List(800) { index -> memo("m-$index") }
                mapper.mapToUiModels(memos, null, null, MediaLocations())
                val firstPass = renders.get()
                val again = mapper.mapToUiModels(memos.asReversed(), null, null, MediaLocations())
                again.map { it.memo.id } shouldBe memos.asReversed().map { it.id }
                (renders.get() - firstPass >= memos.size - 512) shouldBe true
            }
        }
    }

    private fun memo(id: String): Memo = Memo(
        id = id,
        timestamp = 1L,
        content = "content-$id",
        rawContent = "content-$id",
        dateKey = "2026_04_02",
    )
}
