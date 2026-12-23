package com.lomo.domain.usecase

import androidx.paging.PagingSource
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.TagPath
import com.lomo.domain.model.TagSelection
import com.lomo.domain.model.TagSelectionMode
import com.lomo.domain.repository.MemoSearchRepository

class MemoSearchUseCase(private val repository: MemoSearchRepository) {
    fun tagSubtree(tag: String): PagingSource<String, Memo> =
        repository.getMemosByTagPagingSource(TagSelection(TagPath(tag), TagSelectionMode.Subtree))

    /** Empty search input clears the results. A blank reference query may still browse the library. */
    fun getPagingSource(
        query: String,
        filter: MemoListFilter,
        mode: MemoSearchMode = MemoSearchMode.Fulltext,
    ): PagingSource<String, Memo> {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isBlank()) {
            return EmptyMemoPagingSource()
        }
        return repository.searchPagingSource(
            query = normalizedQuery,
            mode = mode,
            filter = filter,
        )
    }

    suspend fun warmup() {
        repository.warmupSearchIndex()
    }
}

private class EmptyMemoPagingSource : PagingSource<String, Memo>() {
    override suspend fun load(params: LoadParams<String>): LoadResult<String, Memo> = LoadResult.Page(
        data = emptyList(),
        prevKey = null,
        nextKey = null,
    )

    override fun getRefreshKey(state: androidx.paging.PagingState<String, Memo>): String? = null
}
