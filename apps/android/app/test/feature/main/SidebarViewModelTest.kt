package com.lomo.app.feature.main

import com.lomo.app.feature.common.AppConfigUiCoordinator
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.app.testing.screen
import com.lomo.domain.model.Memo
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.MemoStatisticsUseCase
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class SidebarViewModelTest : AppFunSpec() {
    private val testDispatcher = StandardTestDispatcher()
    private val memoRepository = FakeMemoStore()
    private val appConfigRepository = FakeAppConfigRepository()
    private val stateHolder = MainSidebarStateHolder()
    private val appConfigCoordinator = AppConfigUiCoordinator(appConfigRepository)

    init {
        extension(MainDispatcherExtension(testDispatcher))

        beforeTest {
            memoRepository.setActiveMemos(emptyList())
        }

        test("sidebarUiState aggregates stats filters invalid dates and sorts tags") {
            runTest {
                val memos = (1..10).map { id ->
                    val dateKey = when (id) {
                        1, 2, 3 -> "2026_03_24"
                        4, 5 -> "2026-03-23"
                        else -> "not-a-date"
                    }
                    val tags = when (id) {
                        in 1..4 -> listOf("beta", "zeta", "alpha")
                        else -> listOf("beta")
                    }
                    Memo(
                        id = id.toString(),
                        timestamp = id * 1000L,
                        content = "memo $id",
                        rawContent = "memo $id",
                        dateKey = dateKey,
                        localDate = when (id) {
                            1, 2, 3 -> LocalDate.of(2026, 3, 24)
                            4, 5 -> LocalDate.of(2026, 3, 23)
                            else -> null
                        },
                        tags = tags,
                    )
                }
                memoRepository.setActiveMemos(memos)

                val viewModel = screen { sidebar() }

                val state = viewModel.sidebarUiState.first { it.stats.memoCount == 10 && it.tags.isNotEmpty() }

                state.stats.memoCount shouldBe 10
                state.stats.tagCount shouldBe 3
                state.stats.dayCount shouldBe 2
                state.memoCountByDate shouldBe mapOf(
                    LocalDate.of(2026, 3, 24) to 3,
                    LocalDate.of(2026, 3, 23) to 2,
                )
                state.tags shouldBe listOf(
                    com.lomo.ui.component.navigation.SidebarTag(name = "beta", count = 10),
                    com.lomo.ui.component.navigation.SidebarTag(name = "alpha", count = 4),
                    com.lomo.ui.component.navigation.SidebarTag(name = "zeta", count = 4),
                )
            }
        }

        test("reopening a stopped sidebar never paints stale tags while the next library loads") {
            runTest {
                val page = screen { sidebar() }
                val entry = Memo(
                    id = "one",
                    timestamp = 1,
                    content = "a",
                    rawContent = "a",
                    dateKey = "2026_05_08",
                    tags = listOf("private"),
                )
                memoRepository.setActiveMemos(listOf(entry))
                page.sidebarUiState.first { it.tags.isNotEmpty() }
                kotlinx.coroutines.delay(60_000)
                memoRepository.setActiveMemos(emptyList())
                val first = page.sidebarUiState.first()
                first.tags shouldBe emptyList()
                first.stats.memoCount shouldBe 0
            }
        }

        test("the session owner clears the query through one explicit reset") {
            runTest {
                val viewModel = screen { sidebar() }

                viewModel.onSearch("meeting")
                viewModel.searchQuery.value shouldBe "meeting"

                stateHolder.clearAll()

                viewModel.searchQuery.value shouldBe ""
            }
        }
    }

    private fun sidebar() = SidebarViewModel(
        statistics = MemoStatisticsUseCase(com.lomo.app.testing.fakes.FakeMemoStatisticsRepository(memoRepository)),
        stateHolder = stateHolder,
        appConfigCoordinator = appConfigCoordinator,
        dispatcherProvider = DispatcherProvider(testDispatcher),
    )
}
