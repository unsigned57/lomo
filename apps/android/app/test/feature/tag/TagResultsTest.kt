package com.lomo.app.feature.tag

import androidx.lifecycle.SavedStateHandle
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeMemoSearchRepository
import com.lomo.app.testing.present
import com.lomo.app.testing.screen
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.TagPath
import com.lomo.domain.model.TagSelection
import com.lomo.domain.model.TagSelectionMode
import com.lomo.domain.repository.MemoSearchRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.koin.core.parameter.parametersOf

@OptIn(ExperimentalCoroutinesApi::class)
class TagResultsTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()

    init {
        extension(MainDispatcherExtension(dispatcher))
        test("a tag lists its subtree only while the open library is readable") {
            runTest {
                val data = MemoCollectionFixture()
                val matches = FakeMemoSearchRepository()
                matches.tags[TagSelection(TagPath("work"), TagSelectionMode.Subtree)] =
                    listOf(collectionMemo("today", "Meeting #work"), collectionMemo("later", "Report #work/weekly"))
                data.engine.clearWorkspace()
                val application = data.start(this, dispatcher) {
                    single<MemoSearchRepository> { matches }
                }
                val model = screen {
                    application.get<TagFilterViewModel> { parametersOf(SavedStateHandle(mapOf("tagName" to "work"))) }
                }
                val list = present(model.pagedUiMemos, dispatcher)
                runCurrent()
                list.size shouldBe 0
                matches.reads shouldBe 0
                data.engine.activateWorkspace(StorageLocation("/library"), null)
                runCurrent()
                model.uiState.value.tagName shouldBe "work"
                list.snapshot().items.map { it.memo.content } shouldBe listOf("Meeting #work", "Report #work/weekly")
                data.engine.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                runCurrent()
                list.size shouldBe 0
                data.engine.publishProjectionFreshness(
                    ProjectionFreshness.Verified(checkNotNull(data.engine.workspaceAuthority.value).projectionRevision),
                )
                runCurrent()
                list.size shouldBe 2
            }
        }

        test("an absent or blank tag cannot open an unfiltered listing") {
            runTest {
                val application = MemoCollectionFixture().start(this, dispatcher) {
                    single<MemoSearchRepository> { FakeMemoSearchRepository() }
                }
                for (route in listOf(SavedStateHandle(), SavedStateHandle(mapOf("tagName" to " ")))) {
                    shouldThrow<IllegalStateException> {
                        TagFilterViewModel(application.get(), application.get(), route)
                    }
                }
            }
        }
    }
}
