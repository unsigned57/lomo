package com.lomo.app.feature.common

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

private const val DEFAULT_PAGE_SIZE = 20
private const val DEFAULT_INITIAL_LOAD_SIZE = 60
private const val DEFAULT_PREFETCH_DISTANCE = 10
private const val DEFAULT_MAX_SIZE = 360
private const val DEFAULT_ENABLE_PLACEHOLDERS = true

fun <Key : Any, Value : Any> memoPager(
    scope: CoroutineScope,
    pageSize: Int = DEFAULT_PAGE_SIZE,
    initialLoadSize: Int = DEFAULT_INITIAL_LOAD_SIZE,
    prefetchDistance: Int = DEFAULT_PREFETCH_DISTANCE,
    enablePlaceholders: Boolean = DEFAULT_ENABLE_PLACEHOLDERS,
    maxSize: Int = DEFAULT_MAX_SIZE,
    initialKey: Key? = null,
    pagingSourceFactory: () -> PagingSource<Key, Value>,
): Flow<PagingData<Value>> = Pager(
    config = memoPagingConfig(
        pageSize = pageSize,
        initialLoadSize = initialLoadSize,
        prefetchDistance = prefetchDistance,
        enablePlaceholders = enablePlaceholders,
        maxSize = maxSize,
    ),
    initialKey = initialKey,
    pagingSourceFactory = pagingSourceFactory,
).flow.cachedIn(scope)

internal fun memoPagingConfig(
    pageSize: Int = DEFAULT_PAGE_SIZE,
    initialLoadSize: Int = DEFAULT_INITIAL_LOAD_SIZE,
    prefetchDistance: Int = DEFAULT_PREFETCH_DISTANCE,
    enablePlaceholders: Boolean = DEFAULT_ENABLE_PLACEHOLDERS,
    maxSize: Int = DEFAULT_MAX_SIZE,
): PagingConfig = PagingConfig(
    pageSize = pageSize,
    initialLoadSize = initialLoadSize,
    prefetchDistance = prefetchDistance,
    enablePlaceholders = enablePlaceholders,
    maxSize = maxOf(maxSize, pageSize + 2 * prefetchDistance),
    jumpThreshold = Int.MIN_VALUE,
)

class LoadingAwarePagingSource<Key : Any, Value : Any>(
    private val delegate: PagingSource<Key, Value>,
    private val onLoadingChanged: ((Boolean) -> Unit)? = null,
    private val onError: ((Throwable) -> Unit)? = null,
    private val onPageLoaded: (suspend (List<Value>) -> Unit)? = null,
) : PagingSource<Key, Value>() {

    init {
        delegate.registerInvalidatedCallback {
            invalidate()
        }
    }

    override val jumpingSupported: Boolean
        get() = delegate.jumpingSupported

    override val keyReuseSupported: Boolean
        get() = delegate.keyReuseSupported

    override fun getRefreshKey(state: PagingState<Key, Value>): Key? = delegate.getRefreshKey(state)

    override suspend fun load(params: LoadParams<Key>): LoadResult<Key, Value> {
        try {
            if (params is LoadParams.Refresh) {
                onLoadingChanged?.invoke(true)
            }
            val result = loadWithPageCallback(params)
            if (result is LoadResult.Error) {
                val failure = result.throwable
                if (failure is CancellationException) throw failure
                onError?.invoke(failure)
            }
            return result
        } finally {
            if (params is LoadParams.Refresh) {
                onLoadingChanged?.invoke(false)
            }
        }
    }

    private suspend fun loadWithPageCallback(params: LoadParams<Key>): LoadResult<Key, Value> = try {
        delegate.load(params).also { result ->
            if (result is LoadResult.Page) onPageLoaded?.invoke(result.data)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        LoadResult.Error(failure)
    }
}
