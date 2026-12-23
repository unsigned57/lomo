package com.lomo.data.engine.store

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import com.lomo.data.engine.SessionNativeBridge
import com.lomo.data.engine.withEngineFailureConversion
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.SessionSearchMode
import com.lomo.nativebridge.SessionSearchOutcome
import com.lomo.nativebridge.SessionSearchRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import com.lomo.nativebridge.StorePageCursor as BridgePageCursor

internal const val DEFAULT_STORE_PAGING_SIZE = 30
private const val SESSION_SEARCH_MAX_PAGE_SIZE = 256

/** Refresh starts at a memo identity. Only a continuation carries a store cursor. */
private class CursorPagingSource<T : Any>(
    private val dispatchers: DispatcherProvider,
    private val identity: (T) -> String,
    private val consumeFocus: (() -> String?)? = null,
    private val minimumSize: Int = DEFAULT_STORE_PAGING_SIZE,
    private val fetch: suspend (Window) -> LoadResult<String, T>,
) : PagingSource<String, T>() {
    override suspend fun load(params: LoadParams<String>): LoadResult<String, T> = withContext(dispatchers.io) {
        try {
            fetch(Window(params, minimumSize))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LoadResult.Error(failure)
        }
    }

    override fun getRefreshKey(state: PagingState<String, T>): String? {
        consumeFocus?.invoke()?.takeIf(String::isNotBlank)?.let { return it }
        val anchor = state.anchorPosition ?: return null
        // The store loads forward. Start before the access hint to keep visible predecessors.
        val size = maxOf(minimumSize, state.config.initialLoadSize, state.config.pageSize)
        val start = anchor - size / 2
        return if (start <= 0) null else state.closestItemToPosition(start)?.let(identity)
    }
}

private class Window(params: LoadParams<String>, minimumSize: Int) {
    val size = params.loadSize.coerceAtLeast(minimumSize)
    val placeholders = params.placeholdersEnabled
    val backward = params is LoadParams.Prepend
    val anchor = (params as? LoadParams.Refresh)?.key?.takeIf(String::isNotBlank)
    val cursor = when (params) {
        is LoadParams.Refresh -> null
        else -> requireNotNull(params.key?.takeIf(String::isNotBlank)) { "A continuation requires a page cursor" }
    }

    fun memos(
        data: List<Memo>,
        previous: String?,
        next: String?,
        before: Long?,
        after: Long?,
    ): LoadResult.Page<String, Memo> = LoadResult.Page(
        data = data,
        prevKey = previous,
        nextKey = next,
        itemsBefore = count(before, known = cursor == null || backward),
        itemsAfter = count(after, known = !backward),
    )

    private fun count(value: Long?, known: Boolean): Int {
        if (value == null) return LoadResult.Page.COUNT_UNDEFINED
        require(value in 0..Int.MAX_VALUE.toLong()) { "Rank $value is outside the paging range" }
        return if (known) value.toInt() else LoadResult.Page.COUNT_UNDEFINED
    }
}

internal fun StoreReadPort.memoPages(
    query: StoreMemoQuery,
    dispatcherProvider: DispatcherProvider,
    previewPrefetcher: (suspend (List<Memo>) -> List<Memo>)?,
    consumeRefreshIdentity: (() -> String?)? = null,
): PagingSource<String, Memo> = CursorPagingSource(dispatcherProvider, Memo::id, consumeRefreshIdentity) { window ->
    val page = queryMemos(query, window.cursor?.let(::StorePageCursor), window.size, window.anchor, window.backward)
    val rows = page.items.map { it.toDomainMemo(it.bodyPreview) }
    window.memos(
        previewPrefetcher?.invoke(rows) ?: rows,
        page.prevCursor?.encoded,
        page.nextCursor?.encoded,
        page.itemsBefore,
        page.itemsAfter,
    )
}

internal fun StoreReadPort.galleryPages(dispatchers: DispatcherProvider): PagingSource<String, GalleryMemo> =
    CursorPagingSource(dispatchers, GalleryMemo::id) { window ->
        val page = try {
            queryGalleryPage(window.cursor?.let(::StorePageCursor), window.size, window.anchor, window.backward)
        } catch (failure: EngineCommandFailureException) {
            if (failure.failure.code == "stale_cursor") return@CursorPagingSource LoadResult.Invalid()
            throw failure
        }
        LoadResult.Page(
            page.items.map(StoreGalleryItem::toDomainGalleryMemo),
            page.prevCursor?.encoded,
            page.nextCursor?.encoded,
        )
    }

internal fun SessionNativeBridge.searchPages(
    query: StoreMemoQuery,
    mode: MemoSearchMode,
    queryEpoch: ULong,
    dispatcherProvider: DispatcherProvider,
    previewPrefetcher: (suspend (List<Memo>) -> List<Memo>)?,
    isEpochCurrent: () -> Boolean,
): PagingSource<String, Memo> = CursorPagingSource(dispatcherProvider, Memo::id, minimumSize = 1) { window ->
    val outcome = withEngineFailureConversion {
        sessionSearch(
            SessionSearchRequest(
                filters = query.filters.toNativeFilters(),
                sort = query.sort.toNativeSort(),
                queryEpoch = queryEpoch,
                mode = when (mode) {
                    MemoSearchMode.Fulltext -> SessionSearchMode.FULLTEXT
                    MemoSearchMode.Fuzzy -> SessionSearchMode.FUZZY
                },
                text = requireNotNull(query.searchText),
                cursor = window.cursor?.let(::BridgePageCursor),
                anchor = window.anchor,
                backward = window.backward,
                countRanks = window.placeholders,
                pageSize = window.size.coerceAtMost(SESSION_SEARCH_MAX_PAGE_SIZE).toUInt(),
            ),
        )
    }
    when (outcome) {
        is SessionSearchOutcome.Discarded -> LoadResult.Invalid()

        is SessionSearchOutcome.Ready -> {
            val page = outcome.page
            val rows = page.items.map { it.summary.toStoreSummary().run { toDomainMemo(bodyPreview) } }
            val previews = previewPrefetcher?.invoke(rows) ?: rows
            if (isEpochCurrent()) {
                window.memos(
                    previews,
                    page.prevCursor?.encoded,
                    page.nextCursor?.encoded,
                    page.itemsBefore?.toLong(),
                    page.itemsAfter?.toLong(),
                )
            } else {
                LoadResult.Invalid()
            }
        }
    }
}
