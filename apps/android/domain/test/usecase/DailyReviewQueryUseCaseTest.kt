package com.lomo.domain.usecase

import com.lomo.domain.model.DailyReviewCandidatePage
import com.lomo.domain.model.DailyReviewCollectionSource
import com.lomo.domain.model.DailyReviewOptions
import com.lomo.domain.model.DailyReviewSort
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.repository.DailyReviewCandidateRepository
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class DailyReviewQueryUseCaseTest : DomainFunSpec() {
    private val source = DailyReviewCollectionSource(LocalDate.of(2026, 1, 1), seed = 7L, pageSize = 3)

    init {
        test("out-of-range page sizes are rejected") {
            shouldThrow<IllegalArgumentException> { source.copy(pageSize = 0) }
            shouldThrow<IllegalArgumentException> { source.copy(pageSize = 201) }
        }

        test("review follows the store's opaque cursor, order and bounds through the last page") {
            val options = DailyReviewOptions(DailyReviewSort.PAST, MemoListFilter(hasAttachment = true))
            val review = DailyReviewQueryUseCase(
                ReviewPages { request ->
                    request.options shouldBe options
                    request.seed shouldBe 7L
                    request.limit shouldBe 3
                    when (request.cursor) {
                        null -> DailyReviewCandidatePage(listOf("b", "a", "b"), "next/α")
                        "next/α" -> DailyReviewCandidatePage(listOf("removed", "seen", "c"), null)
                        else -> error("unknown cursor")
                    }
                },
            )
            val first = review.loadPage(source.copy(options = options, excludeIds = setOf("seen")))
            first.memos.map(Memo::id) shouldBe listOf("b", "a")
            val last = review.loadPage(first.nextSource)
            last.memos.map(Memo::id) shouldBe listOf("c")
            last.nextSource.exhausted shouldBe true
            val offline = DailyReviewQueryUseCase(ReviewPages { error("terminal page requested again") })
            offline.loadPage(last.nextSource).memos shouldBe emptyList()
        }

        test("an empty page can continue past removed entries") {
            val review = DailyReviewQueryUseCase(
                ReviewPages { request ->
                    if (request.cursor == null) {
                        DailyReviewCandidatePage(listOf("removed"), "more")
                    } else {
                        DailyReviewCandidatePage(emptyList(), null)
                    }
                },
            )
            val first = review.loadPage(source)
            first.memos shouldBe emptyList()
            first.nextSource.exhausted shouldBe false
            review.loadPage(first.nextSource).nextSource.exhausted shouldBe true
        }

        test("a rejected cursor is surfaced, never restarted at the first page") {
            val review = DailyReviewQueryUseCase(ReviewPages { throw IllegalArgumentException("stale_cursor") })
            shouldThrow<IllegalArgumentException> { review.loadPage(source.copy(cursor = "expired")) }
        }
    }
}

private data class Request(val options: DailyReviewOptions, val seed: Long, val cursor: String?, val limit: Int)

private class ReviewPages(private val page: (Request) -> DailyReviewCandidatePage) : DailyReviewCandidateRepository {
    override suspend fun getDailyReviewPage(options: DailyReviewOptions, seed: Long, cursor: String?, limit: Int) =
        page(Request(options, seed, cursor, limit))

    override suspend fun getMemoById(id: String): Memo? = when (id) {
        "removed" -> null
        "seen" -> error("an excluded memo must not be loaded")
        else -> Memo(id = id, timestamp = 1, content = id, rawContent = id, dateKey = "2026_01_01")
    }
}
