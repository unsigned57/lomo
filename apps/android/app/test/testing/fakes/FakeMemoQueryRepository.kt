package com.lomo.app.testing.fakes

import androidx.paging.PagingSource
import com.lomo.domain.model.DailyReviewCandidatePage
import com.lomo.domain.model.DailyReviewOptions
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.repository.MemoQueryRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class FakeMemoQueryRepository(
    private val store: FakeMemoStore,
    private val reviewRows: (DailyReviewOptions) -> List<String> = { store.currentActiveMemos().map(Memo::id) },
) : MemoQueryRepository {
    override fun getGalleryItemsPagingSource(): PagingSource<String, com.lomo.domain.model.GalleryMemo> =
        store.galleryPagingSource()

    override suspend fun getRecentMemos(limit: Int): List<Memo> = store.recentActiveMemos(limit)

    override suspend fun getMemoCount(): Int = store.activeMemoCount()

    override fun observeListProjection(): Flow<com.lomo.domain.model.MemoProjectionPublication> =
        store.observeMemoCount().map { count ->
            com.lomo.domain.model.MemoProjectionPublication(coreRevision = count.toLong())
        }

    override suspend fun getDailyReviewPage(
        options: DailyReviewOptions,
        seed: Long,
        cursor: String?,
        limit: Int,
    ): DailyReviewCandidatePage {
        val ids = reviewRows(options)
        check(cursor == null && ids.size <= limit) { "Expected a single bounded review page" }
        return DailyReviewCandidatePage(ids, null)
    }

    override fun getMainListPagingSource(spec: MemoQuerySpec): PagingSource<String, Memo> =
        store.mainListPagingSourceFor(spec)

    override suspend fun rankInMainListQuery(spec: MemoQuerySpec, id: String): Int? =
        store.rankInMainListQuery(spec, id)

    override fun reanchorMainListToIdentity(id: String) {
        store.reanchorMainListToIdentity(id)
    }

    override suspend fun getMemoById(id: String): Memo? = store.findActiveMemoById(id)

    override fun isSyncing(): Flow<Boolean> = store.observeSyncing()
}
