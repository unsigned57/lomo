package com.lomo.app.feature.review

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.collectWhileSubscribed
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeDailyReviewSessionRepository
import com.lomo.app.testing.fakes.FakeMemoQueryRepository
import com.lomo.app.testing.screen
import com.lomo.domain.model.DailyReviewOptions
import com.lomo.domain.model.DailyReviewSort
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.repository.DailyReviewCandidateRepository
import com.lomo.domain.repository.DailyReviewSessionRepository
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DailyReviewViewModelTest : AppFunSpec() {
    private val testDispatcher = StandardTestDispatcher()
    private val fixture = MemoCollectionFixture()
    private val memoRepository = fixture.store
    private val tasks = fixture.tasks
    private val dailyReviewSessionRepository = FakeDailyReviewSessionRepository()
    private val photos = DailyReviewOptions(
        sort = DailyReviewSort.RANDOM,
        filter = MemoListFilter(hasAttachment = true),
    )
    private val queries = FakeMemoQueryRepository(memoRepository) { options ->
        when (options) {
            DailyReviewOptions() -> memoRepository.currentActiveMemos().map(Memo::id)
            photos -> listOf("photo")
            else -> error("Unexpected review options: $options")
        }
    }

    init {
        extension(MainDispatcherExtension(testDispatcher))

        test("a review card can be checked and unchecked without losing its page after each commit") {
            runTest {
                val first = sampleMemo("first")
                val todo = collectionMemo("todo", "- [ ] task")
                val completed = collectionMemo(
                    "todo",
                    "- [x] task",
                ).copy(contentRevision = 2L, fileFingerprint = "done")
                val reopened = todo.copy(contentRevision = 3L, fileFingerprint = "reopened")
                tasks.onToggle = { target ->
                    val current = memoRepository.currentActiveMemos().single { it.id == target.memoId }
                    check(
                        target.contentRevision == current.contentRevision &&
                            target.fileFingerprint == current.fileFingerprint,
                    )
                    val result = when (current) {
                        todo -> completed
                        completed -> reopened
                        else -> error("Unexpected task $current")
                    }
                    memoRepository.setActiveMemos(listOf(first, result))
                }
                memoRepository.setActiveMemos(listOf(first, todo))
                val review = createViewModel()
                advanceUntilIdle()
                review.onPageChanged(1)
                for (expected in listOf(completed, reopened)) {
                    advanceUntilIdle()
                    val current = review.uiState.value.shouldBeInstanceOf<DailyReviewScreenState.Ready>()
                    review.toggleTodo(current.memos[1].memo, MarkdownSourceSpan(2u, 5u))
                    advanceUntilIdle()
                    val updated = review.uiState.value.shouldBeInstanceOf<DailyReviewScreenState.Ready>()
                    updated.pageIndex shouldBe 1
                    updated.memos[1].memo shouldBe expected
                    updated.errorMessage shouldBe null
                }
            }
        }

        test("selecting photos resets the page and persists the filter with matching results") {
            runTest {
                memoRepository.setActiveMemos(
                    listOf(sampleMemo("plain"), sampleMemo("photo").copy(imageUrls = listOf("photo.jpg"))),
                )
                val viewModel = createViewModel()
                fun current(): DailyReviewScreenState.Ready {
                    advanceUntilIdle()
                    return viewModel.uiState.value.shouldBeInstanceOf<DailyReviewScreenState.Ready>()
                }

                current().memos.map { it.memo.id } shouldBe listOf("plain", "photo")
                viewModel.onPageChanged(1)
                current().pageIndex shouldBe 1
                viewModel.updateReviewOptions(photos)
                val ready = current()
                ready.memos.map { it.memo.id } shouldBe listOf("photo")
                ready.pageIndex shouldBe 0
                ready.options shouldBe photos
                dailyReviewSessionRepository.getSession()?.options shouldBe photos
            }
        }
    }

    private fun TestScope.createViewModel(): DailyReviewViewModel {
        val application = fixture.start(this, testDispatcher) {
            single<DailyReviewCandidateRepository> { queries }
            single<DailyReviewSessionRepository> { dailyReviewSessionRepository }
        }
        return screen { application.get<DailyReviewViewModel>() }.also { collectWhileSubscribed(it.uiState) }
    }

    private fun sampleMemo(id: String): Memo = Memo(
        id = id,
        timestamp = 1L,
        content = id,
        rawContent = "- 10:00 $id",
        dateKey = "2026_04_16",
    )
}
