package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.app.testing.homeScreen
import com.lomo.app.testing.present
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MainStartupPagingTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("opening home does bounded work and scrolling reaches every note in order") {
            runTest(dispatcher) {
                val notes = List(113) { index -> collectionMemo("note-$index", "Diary $index") }
                val library = MemoCollectionFixture()
                library.store.setActiveMemos(notes)
                val rendered = mutableListOf<String>()
                val graph = library.startHome(this, dispatcher) {
                    single<MarkdownWorkspaceRepository> { FakeMarkdownWorkspaceRepository(onRender = rendered::add) }
                }
                val home = homeScreen(graph)
                val list = present(home.pagedUiMemos, dispatcher)
                runCurrent()
                advanceUntilIdle()
                runCurrent()

                list.snapshot().items.first().processedContent shouldBe "Diary 0"
                // A cold start fits within one normal feed load, independent of the page split.
                (library.store.mainListPageLoads.sum() <= 60) shouldBe true
                (rendered.size <= 60) shouldBe true

                val seen = notes.indices.map { index ->
                    val row = checkNotNull(list[index])
                    runCurrent()
                    row.memo.id to row.processedContent
                }
                seen shouldBe notes.map { it.id to it.content }
                list.size shouldBe notes.size
            }
        }
    }
}
