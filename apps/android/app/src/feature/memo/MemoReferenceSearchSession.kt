package com.lomo.app.feature.memo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import org.koin.compose.koinInject

private const val REFERENCE_RESULTS_PAGE_SIZE = 20
private const val REFERENCE_SEARCH_DEBOUNCE_MS = 160L

@Composable
internal fun rememberReferenceSearchResults(
    query: String,
    searchMode: MemoSearchMode,
    editorId: String?,
): LazyPagingItems<ReferenceSearchCandidate> {
    val search = koinInject<MemoSearchRepository>()
    val mapper = koinInject<MemoUiMapper>()
    val authority = koinInject<AppConfigStateProvider>().admittedAuthority
    val text = query.trim()
    // Key the cache by query, not by the panel layout or IME insets.
    return key(text, searchMode, editorId, search, mapper, authority) {
        val scope = rememberCoroutineScope()
        val pages = remember {
            val config = memoPagingConfig(
                pageSize = REFERENCE_RESULTS_PAGE_SIZE,
                initialLoadSize = REFERENCE_RESULTS_PAGE_SIZE,
                enablePlaceholders = false,
            )
            authority.onStart {
                if (text.isNotEmpty()) delay(REFERENCE_SEARCH_DEBOUNCE_MS)
            }.memoPages(scope, config) {
                LoadingAwarePagingSource(
                    delegate = search.searchPagingSource(text, searchMode, MemoListFilter()),
                    onPageLoaded = mapper::prefetchPreviews,
                )
            }.map { page ->
                page.filter { it.id != editorId && !it.isPending && !it.isDeleted }.map { memo ->
                    ReferenceSearchCandidate(
                        memo = memo,
                        previewText = extractReferenceCandidatePreviewText(mapper.plainTextPreview(memo), memo.content),
                        tags = memo.tags.toImmutableList(),
                    )
                }
            }.cachedIn(scope)
        }
        pages.collectAsLazyPagingItems()
    }
}
