package com.lomo.app.testing.fakes

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.lomo.app.testing.collectionMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.TagSelection
import com.lomo.domain.repository.MemoSearchRepository

/** Supplies asynchronous responses for loading and cancellation tests only. */
internal class FakeMemoSearchRepository : MemoSearchRepository {
    private val pages = mutableMapOf<Pair<String, String?>, PagingSource.LoadResult<String, Memo>>()
    val tags = mutableMapOf<TagSelection, List<Memo>>()
    var beforeLoad: suspend (String) -> Unit = {}
    var reads = 0
        private set

    fun matches(query: String, vararg rows: String) = pagedMatches(query, rows.toList())

    fun pagedMatches(query: String, vararg groups: List<String>) {
        var cursor: String? = null
        for ((index, rows) in groups.withIndex()) {
            val next = if (index == groups.lastIndex) null else "cursor-$index"
            pages[query to cursor] =
                PagingSource.LoadResult.Page(rows.map { collectionMemo(it) }, null, next)
            cursor = next
        }
    }

    fun reject(query: String, error: Exception) {
        pages[query to null] = PagingSource.LoadResult.Error(error)
    }

    override fun getMemosByTagPagingSource(selection: TagSelection): PagingSource<String, Memo> = memoSource {
        reads++
        PagingSource.LoadResult.Page(tags.getValue(selection), null, null)
    }

    override fun searchPagingSource(
        query: String,
        mode: MemoSearchMode,
        filter: MemoListFilter,
    ): PagingSource<String, Memo> = memoSource { params ->
        reads++
        beforeLoad(query)
        pages.getValue(query to params.key)
    }

    override suspend fun warmupSearchIndex() = Unit
}

internal fun memoSource(
    read: suspend (PagingSource.LoadParams<String>) -> PagingSource.LoadResult<String, Memo>,
): PagingSource<String, Memo> = object : PagingSource<String, Memo>() {
    override suspend fun load(params: LoadParams<String>) = read(params)
    override fun getRefreshKey(state: PagingState<String, Memo>): String? = null
}
