package com.lomo.app.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.lomo.app.feature.common.EditableMemoCollection
import com.lomo.app.feature.common.EditableMemoCollectionDependencies
import com.lomo.app.feature.common.LoadingAwarePagingSource
import com.lomo.app.feature.common.MemoListFilterController
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.memoPages
import com.lomo.app.feature.common.memoPagingConfig
import com.lomo.app.feature.main.MemoUiModel
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.usecase.MemoSearchUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val SEARCH_QUERY_DEBOUNCE_MILLIS = 300L

data class SearchScreenState(
    val query: String = "",
    val searchMode: MemoSearchMode = MemoSearchMode.Fulltext,
    val filter: MemoListFilter = MemoListFilter(),
    val isSearching: Boolean = false,
    val activeQuery: String = "",
)

@OptIn(FlowPreview::class)
class SearchViewModel(dependencies: EditableMemoCollectionDependencies, private val search: MemoSearchUseCase) :
    ViewModel() {
    internal val collection = EditableMemoCollection(dependencies, viewModelScope)
    private val filters = MemoListFilterController()
    private val query = MutableStateFlow("")
    private val mode = MutableStateFlow(MemoSearchMode.Fulltext)
    private val authority = dependencies.appConfigStateProvider.admittedAuthority
    private val active = MutableStateFlow<SearchQueryInput?>(null)
    private val loaded = MutableStateFlow<SearchQueryInput?>(null)
    private val request = combine(query, filters.filter, mode, authority) { text, filter, searchMode, current ->
        if (current == null || text.isBlank()) null else SearchQueryInput(text.trim(), filter, searchMode, current)
    }.distinctUntilChanged()

    private val queryControls = combine(query, filters.filter, mode) { text, filter, searchMode ->
        Triple(text, filter, searchMode)
    }

    val uiState: StateFlow<SearchScreenState> =
        combine(queryControls, request, loaded, active) { (text, filter, searchMode), pending, completed, committed ->
            SearchScreenState(
                query = text,
                searchMode = searchMode,
                filter = filter,
                isSearching = pending != null && (pending != completed || committed != pending),
                activeQuery = if (text.isBlank()) "" else completed?.query.orEmpty(),
            )
        }.stateIn(viewModelScope, appWhileSubscribed(), SearchScreenState())

    private val results = active
        .memoPages(viewModelScope, memoPagingConfig(enablePlaceholders = false)) { input ->
            LoadingAwarePagingSource(
                delegate = search.getPagingSource(input.query, input.filter, input.mode),
                onRefreshFinished = { if (active.value === input) loaded.value = input },
                onError = { collection.actions.report(it, "Failed to search memos") },
            )
        }

    val pagedUiMemos: Flow<PagingData<MemoUiModel>> =
        combine(collection.media, results, dependencies.memoUiMapper::mapPage)
            .cachedIn(viewModelScope)

    internal val screenCommands = SearchScreenCommands(
        onQueryChanged = { query.value = it },
        onToggleSearchMode = {
            mode.value = if (mode.value == MemoSearchMode.Fulltext) MemoSearchMode.Fuzzy else MemoSearchMode.Fulltext
        },
        onTodoClick = collection::toggleTodo,
        onEditorOpenFailure = collection::reportError,
        exitAnimationRegistry = collection.actions.exitAnimationRegistry,
        filterController = filters,
    )

    init {
        viewModelScope.launch {
            request.debounce { if (it == null) 0L else SEARCH_QUERY_DEBOUNCE_MILLIS }.collect { next ->
                if (next != active.value) {
                    // Keep highlights aligned with the rows still displayed during refresh.
                    if (next?.authority != loaded.value?.authority) loaded.value = null
                    active.value = next
                }
            }
        }
        viewModelScope.launch {
            authority.filterNotNull().collect {
                try {
                    search.warmup()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    collection.actions.report(error, "Failed to prepare search index")
                }
            }
        }
    }
}

private data class SearchQueryInput(
    val query: String,
    val filter: MemoListFilter,
    val mode: MemoSearchMode,
    val authority: WorkspaceAuthority,
)
