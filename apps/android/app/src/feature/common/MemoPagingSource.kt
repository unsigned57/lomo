package com.lomo.app.feature.common

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

private const val DEFAULT_PAGE_SIZE = 20
private const val DEFAULT_INITIAL_LOAD_SIZE = 60
private const val DEFAULT_PREFETCH_DISTANCE = 10
private const val DEFAULT_MAX_SIZE = 360
private const val DEFAULT_ENABLE_PLACEHOLDERS = true

/**
 * Each screen keeps only its current query alive. A revoked mount publishes an empty list
 * immediately and closing the query unregisters the active source from the store.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <Input : Any, Row : Any> Flow<Input?>.memoPages(
    scope: CoroutineScope,
    config: PagingConfig = memoPagingConfig(),
    initialKey: String? = null,
    source: (Input) -> PagingSource<String, Row>,
): Flow<PagingData<Row>> = distinctUntilChanged().flatMapLatest { input ->
    if (input == null) {
        flowOf(PagingData.empty<Row>())
    } else {
        flow {
            var active: PagingSource<String, Row>? = null
            try {
                emitAll(Pager(config, initialKey) { source(input).also { active = it } }.flow)
            } finally {
                active?.invalidate()
            }
        }
    }
}.cachedIn(scope)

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
    private val onRefreshFinished: (() -> Unit)? = null,
    private val onError: ((Throwable) -> Unit)? = null,
    private val onPageLoaded: (suspend (List<Value>) -> Unit)? = null,
) : PagingSource<Key, Value>() {

    init {
        delegate.registerInvalidatedCallback(::invalidate)
        registerInvalidatedCallback(delegate::invalidate)
    }

    override val jumpingSupported: Boolean
        get() = delegate.jumpingSupported

    override val keyReuseSupported: Boolean
        get() = delegate.keyReuseSupported

    override fun getRefreshKey(state: PagingState<Key, Value>): Key? = delegate.getRefreshKey(state)

    override suspend fun load(params: LoadParams<Key>): LoadResult<Key, Value> {
        val result = loadWithPageCallback(params)
        if (result is LoadResult.Error) {
            val failure = result.throwable
            if (failure is CancellationException) throw failure
            onError?.invoke(failure)
        }
        if (params is LoadParams.Refresh) onRefreshFinished?.invoke()
        return result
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
