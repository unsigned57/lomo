package com.lomo.domain.usecase

import com.lomo.domain.model.DailyReviewCollectionPage
import com.lomo.domain.model.DailyReviewCollectionSource
import com.lomo.domain.repository.DailyReviewCandidateRepository
import com.lomo.domain.repository.MemoLookup

/** Hydrates one bounded owner-ordered page; Kotlin never reshuffles an engine query. */
class DailyReviewQueryUseCase(private val repository: DailyReviewCandidateRepository) : MemoLookup by repository {
    suspend fun loadPage(source: DailyReviewCollectionSource): DailyReviewCollectionPage {
        if (source.exhausted) return DailyReviewCollectionPage(emptyList(), source)
        val page = repository.getDailyReviewPage(source.options, source.seed, source.cursor, source.pageSize)
        val memos = page.ids.distinct().filterNot(source.excludeIds::contains).mapNotNull { id ->
            // behavior-contract: loop-io-ok: one bounded candidate page; hydrate at most pageSize memos
            repository.getMemoById(id)
        }
        return DailyReviewCollectionPage(
            memos,
            source.copy(cursor = page.nextCursor, exhausted = page.nextCursor == null),
        )
    }
}
