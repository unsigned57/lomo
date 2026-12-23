package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.domain.model.Memo
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

@OptIn(ExperimentalCoroutinesApi::class)
class MemoUiMapperDispatcherTest :
    FunSpec({
        test("given full memo and todo update when mapped on the UI lane then rendering runs on the background lane") {
            runTest {
                val background = StandardTestDispatcher(testScheduler)
                val rendered = mutableListOf<String>()
                val mapper = MemoUiMapper(
                    dispatcherProvider = DispatcherProvider(background),
                    markdownWorkspaceRepository = FakeMarkdownWorkspaceRepository(onRender = rendered::add),
                )
                val original = Memo(
                    id = "memo",
                    timestamp = 1L,
                    content = "[ ] task",
                    rawContent = "[ ] task",
                    dateKey = "2026_11_01",
                )
                for (memo in listOf(original, original.copy(content = "[x] task", rawContent = "[x] task"))) {
                    val previousRenders = rendered.toList()
                    val mapping = async(UnconfinedTestDispatcher(testScheduler)) {
                        mapper.mapToUiModel(memo, null, null, MediaLocations())
                    }
                    // The UI caller has returned before the scheduled parse can run.
                    rendered shouldBe previousRenders
                    mapping.isCompleted shouldBe false
                    yield()
                    mapping.await().renderDocument.plainText shouldBe memo.content
                    rendered.last() shouldBe memo.content
                }
            }
        }
    })
