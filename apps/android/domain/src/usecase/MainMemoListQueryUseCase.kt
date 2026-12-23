package com.lomo.domain.usecase

import androidx.paging.PagingSource
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.repository.MainListQueryRepository
import com.lomo.domain.repository.MemoListQueryRepository
import kotlinx.coroutines.flow.Flow

class MainMemoListQueryUseCase(
    private val mainListQueryRepository: MainListQueryRepository,
    private val memoListQueryRepository: MemoListQueryRepository,
) {
    fun getMainListPagingSource(spec: MemoQuerySpec): PagingSource<String, Memo> =
        mainListQueryRepository.getMainListPagingSource(spec)

    fun getGalleryItemsPagingSource(): PagingSource<String, GalleryMemo> =
        memoListQueryRepository.getGalleryItemsPagingSource()

    suspend fun rankInDefaultMainList(id: String): Int? = rankInMainListQuery(MemoQuerySpec.fromFilter(), id)

    suspend fun rankInMainListQuery(spec: MemoQuerySpec, id: String): Int? =
        mainListQueryRepository.rankInMainListQuery(spec, id)

    fun reanchorMainListToIdentity(id: String) {
        mainListQueryRepository.reanchorMainListToIdentity(id)
    }

    suspend fun getMemoById(id: String): Memo? = mainListQueryRepository.getMemoById(id)

    fun observeListProjection(): Flow<com.lomo.domain.model.MemoProjectionPublication> =
        memoListQueryRepository.observeListProjection()

    fun isSyncing(): Flow<Boolean> = mainListQueryRepository.isSyncing()
}
