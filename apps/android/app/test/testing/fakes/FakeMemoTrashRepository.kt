package com.lomo.app.testing.fakes

import androidx.paging.PagingSource
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.repository.MemoTrashRepository

class FakeMemoTrashRepository(private val store: FakeMemoStore) : MemoTrashRepository {
    override fun getDeletedMemosPagingSource(): PagingSource<String, Memo> = memoSource { params ->
        val rows = store.currentDeletedMemos()
        check(rows.size <= params.loadSize)
        PagingSource.LoadResult.Page(rows, null, null)
    }

    override suspend fun restoreMemo(memo: Memo, operationId: MemoOperationId) = store.restoreDeletedMemo(memo)

    override suspend fun deletePermanently(memo: Memo, operationId: MemoOperationId) =
        store.removeDeletedMemoPermanently(memo)

    override suspend fun clearTrash(operationId: MemoOperationId) = store.removeAllDeletedMemos()
}
