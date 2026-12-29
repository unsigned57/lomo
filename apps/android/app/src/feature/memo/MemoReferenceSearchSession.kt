package com.lomo.app.feature.memo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.filter
import androidx.paging.map
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.common.LoadingAwarePagingSource
import com.lomo.app.feature.common.memoPages
import com.lomo.app.feature.common.memoPagingConfig
import com.lomo.app.feature.main.MemoUiMapper
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.repository.MemoSearchRepository
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.koin.compose.koinInject

private const val REFERENCE_RESULTS_PAGE_SIZE = 20
private const val REFERENCE_SEARCH_DEBOUNCE_MS = 160L

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@Composable
internal fun rememberReferenceSearchResults(
    query: String,
    searchMode: MemoSearchMode,
    editorId: String?,
): LazyPagingItems<ReferenceSearchCandidate> {
    val search = koinInject<MemoSearchRepository>()
    val mapper = koinInject<MemoUiMapper>()
    val authority = koinInject<AppConfigStateProvider>().admittedAuthority
    val scope = rememberCoroutineScope()
    val queryFlow = remember { MutableStateFlow(query.trim()) }
    LaunchedEffect(query) {
        queryFlow.value = query.trim()
    }
    val modeFlow = remember { MutableStateFlow(searchMode) }
    LaunchedEffect(searchMode) {
        modeFlow.value = searchMode
    }
    val pages = remember(editorId, search, mapper, authority, scope) {
        val config = memoPagingConfig(
            pageSize = REFERENCE_RESULTS_PAGE_SIZE,
            initialLoadSize = REFERENCE_RESULTS_PAGE_SIZE,
            enablePlaceholders = false,
        )
        queryFlow
            .debounce { text -> if (text.isEmpty()) 0L else REFERENCE_SEARCH_DEBOUNCE_MS }
            .distinctUntilChanged()
            .flatMapLatest { text ->
                modeFlow.flatMapLatest { mode ->
                    authority.memoPages(scope, config) {
                        LoadingAwarePagingSource(
                            delegate = search.searchPagingSource(text, mode, MemoListFilter()),
                            onPageLoaded = mapper::prefetchPreviews,
                        )
                    }.map { page ->
                        page.filter { it.id != editorId && !it.isPending && !it.isDeleted }.map { memo ->
                            ReferenceSearchCandidate(
                                memo = memo,
                                previewText = extractReferenceCandidatePreviewText(
                                    mapper.plainTextPreview(memo),
                                    memo.content,
                                ),
                                tags = memo.tags.toImmutableList(),
                            )
                        }
                    }
                }
            }
            .cachedIn(scope)
    }
    return pages.collectAsLazyPagingItems()
}
