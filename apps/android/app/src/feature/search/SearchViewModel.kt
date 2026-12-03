package com.lomo.app.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.common.AppConfigUiCoordinator
import com.lomo.app.feature.common.LoadingAwarePagingSource
import com.lomo.app.feature.common.MemoCollectionActionStateHolder
import com.lomo.app.feature.common.MemoCollectionCapabilities
import com.lomo.app.feature.common.MemoCollectionProjectionMapper
import com.lomo.app.feature.common.MemoCollectionUiState
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.memoPager
import com.lomo.app.feature.main.MainWorkspaceCoordinator
import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.feature.memo.MemoEditSession
import com.lomo.app.feature.memo.MemoEditorSubmissionId
import com.lomo.app.feature.preferences.AppPreferencesState
import com.lomo.app.provider.MediaLocations
import com.lomo.app.provider.MediaResolver
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.MemoSortOption
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.usecase.DeleteMemoUseCase
import com.lomo.domain.usecase.LoadEditableMemoUseCase
import com.lomo.domain.usecase.ObserveActiveDayCountUseCase
import com.lomo.domain.usecase.SaveImageUseCase
import com.lomo.domain.usecase.SearchMemosPageUseCase
import com.lomo.domain.usecase.ToggleMemoCheckboxUseCase
import com.lomo.domain.usecase.UpdateMemoContentUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate

private const val SEARCH_QUERY_DEBOUNCE_MILLIS = 300L
private const val SEARCH_PAGE_SIZE = 20
private const val SEARCH_INITIAL_LOAD_SIZE = 60
private const val SEARCH_PREFETCH_DISTANCE = 10
private const val SEARCH_ENABLE_PLACEHOLDERS = false

sealed interface SearchScreenState {
    data class Idle(val searchMode: MemoSearchMode) : SearchScreenState

    data class Querying(val query: String, val searchMode: MemoSearchMode) : SearchScreenState
}

/** Collaborators of the search screen. */
data class SearchViewModelDependencies(
    val diagnostics: EngineDiagnosticsRecorder,
    val observeActiveDayCountUseCase: ObserveActiveDayCountUseCase,
    val appConfigStateProvider: AppConfigStateProvider,
    val appConfigUiCoordinator: AppConfigUiCoordinator,
    val imageMapProvider: MediaResolver,
    val projectionMapper: MemoCollectionProjectionMapper,
    val searchMemosPageUseCase: SearchMemosPageUseCase,
    val deleteMemoUseCase: DeleteMemoUseCase,
    val updateMemoContentUseCase: UpdateMemoContentUseCase,
    val saveImageUseCase: SaveImageUseCase,
    val toggleMemoCheckboxUseCase: ToggleMemoCheckboxUseCase,
    val loadEditableMemoUseCase: LoadEditableMemoUseCase,
    val workspaceCoordinator: MainWorkspaceCoordinator,
)

class SearchViewModel(dependencies: SearchViewModelDependencies) : ViewModel() {
    private val observeActiveDayCountUseCase = dependencies.observeActiveDayCountUseCase
    private val appConfigStateProvider = dependencies.appConfigStateProvider
    private val appConfigUiCoordinator = dependencies.appConfigUiCoordinator
    private val imageMapProvider = dependencies.imageMapProvider
    private val projectionMapper = dependencies.projectionMapper
    private val searchMemosPageUseCase = dependencies.searchMemosPageUseCase
    private val deleteMemoUseCase = dependencies.deleteMemoUseCase
    private val updateMemoContentUseCase = dependencies.updateMemoContentUseCase
    private val saveImageUseCase = dependencies.saveImageUseCase
    private val toggleMemoCheckboxUseCase = dependencies.toggleMemoCheckboxUseCase
    private val loadEditableMemoUseCase = dependencies.loadEditableMemoUseCase
    private val workspaceCoordinator = dependencies.workspaceCoordinator
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery
    val searchFilterController = com.lomo.app.feature.common.MemoListFilterController()
    val searchFilter: StateFlow<MemoListFilter> = searchFilterController.filter
    private val _searchMode = MutableStateFlow(MemoSearchMode.Fulltext)
    val searchMode: StateFlow<MemoSearchMode> = _searchMode
    val uiState: StateFlow<SearchScreenState> =
        combine(_searchQuery, _searchMode) { query, mode ->
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                SearchScreenState.Idle(mode)
            } else {
                SearchScreenState.Querying(query = trimmed, searchMode = mode)
            }
        }.stateIn(
            viewModelScope,
            appWhileSubscribed(),
            SearchScreenState.Idle(MemoSearchMode.Fulltext),
        )

    val activeDayCount: StateFlow<Int> =
        observeActiveDayCountUseCase()
            .stateIn(viewModelScope, appWhileSubscribed(), 0)

    @OptIn(FlowPreview::class)
    private val rawSearchQueryInput =
        combine(
            _searchQuery,
            searchFilterController.filter,
            _searchMode,
            workspaceCoordinator.mount
                .map { it.admittedAuthority }
                .distinctUntilChanged(),
        ) { rawQuery, filter, mode, authority ->
            authority?.let {
                SearchQueryInput(
                    query = rawQuery.trim(),
                    filter = filter,
                    mode = mode,
                    authority = it,
                )
            }
        }.distinctUntilChanged()

    @OptIn(FlowPreview::class)
    private val searchQueryInput =
        rawSearchQueryInput
            .debounce { input ->
                if (input == null || input.query.isBlank()) 0L else SEARCH_QUERY_DEBOUNCE_MILLIS
            }

    private val _lastLoadedQueryInput = MutableStateFlow<SearchQueryInput?>(null)

    val isSearching: StateFlow<Boolean> =
        combine(
            rawSearchQueryInput,
            _lastLoadedQueryInput,
        ) { raw, loaded ->
            raw != null && raw.query.isNotBlank() && raw != loaded
        }.stateIn(
            viewModelScope,
            appWhileSubscribed(),
            false,
        )

    private val mappingInput =
        combine(
            appConfigStateProvider.rootDirectory,
            appConfigStateProvider.imageDirectory,
            imageMapProvider.imageMap,
        ) { root, img, map -> UiMappingInput(root, img, map) }
            .distinctUntilChanged { old, new -> old.sameForPaging(new) }
            .stateIn(viewModelScope, appWhileSubscribed(), UiMappingInput.EMPTY)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val searchPagedMemos: StateFlow<PagingData<Memo>?> =
        searchQueryInput
            .flatMapLatest { input ->
                if (input == null || input.query.isBlank()) {
                    flowOf(PagingData.empty())
                } else {
                    memoPager(
                        scope = viewModelScope,
                        pageSize = SEARCH_PAGE_SIZE,
                        initialLoadSize = SEARCH_INITIAL_LOAD_SIZE,
                        prefetchDistance = SEARCH_PREFETCH_DISTANCE,
                        enablePlaceholders = SEARCH_ENABLE_PLACEHOLDERS,
                        pagingSourceFactory = {
                            LoadingAwarePagingSource(
                                delegate = searchMemosPageUseCase.getPagingSource(
                                    query = input.query,
                                    filter = input.filter,
                                    mode = input.mode,
                                ),
                                onLoadingChanged = { loading ->
                                    if (!loading) {
                                        _lastLoadedQueryInput.value = input
                                    }
                                },
                                onError = { throwable ->
                                    actionStateHolder.errors.report(throwable, "Failed to search memos")
                                },
                            )
                        },
                    )
                }
            }
            .cachedIn(viewModelScope)
            .stateIn(viewModelScope, appWhileSubscribed(), null)

    val pagedUiMemos: Flow<PagingData<MemoUiModel>> =
        combine(
            mappingInput,
            searchPagedMemos.filterNotNull(),
        ) { mapInput, pagingData ->
            pagingData.map { memo ->
                projectionMapper.memoUiMapper.peekOrMapToCachedUiModel(
                    memo = memo,
                    rootPath = mapInput.root,
                    imagePath = mapInput.img,
                    imageMap = mapInput.map,
                    reminders = memo.reminders,
                )
            }
        }.cachedIn(viewModelScope)

    private val actionStateHolder =
        MemoCollectionActionStateHolder(
            diagnostics = dependencies.diagnostics,
            capabilities =
            MemoCollectionCapabilities.Editable(
                deleteMemo = deleteMemoUseCase::invoke,
                updateMemo = updateMemoContentUseCase::invoke,
                toggleTodo = { memo, actionSpan ->
                    toggleMemoCheckboxUseCase(memo = memo, actionSpan = actionSpan)
                },
                saveImage = { source, draftId ->
                    saveImageUseCase.saveWithCacheSyncStatus(source, draftId)
                },
                loadEditableMemo = loadEditableMemoUseCase::invoke,
            ),
            scope = viewModelScope,
            mapToUiModel = { memo ->
                projectionMapper.memoUiMapper.peekOrMapToCachedUiModel(
                    memo = memo,
                    rootPath = rootDirectory.value,
                    imagePath = imageDirectory.value,
                    imageMap = imageMap.value,
                    reminders = memo.reminders,
                )
            },
        )

    val appPreferences: StateFlow<AppPreferencesState> = appConfigStateProvider.appPreferences
    val errorMessage: StateFlow<String?> = actionStateHolder.errorMessage
    val deletingMemoIds: StateFlow<Set<String>> = actionStateHolder.deletingMemoIds
    val exitAnimationRegistry = actionStateHolder.exitAnimationRegistry
    val collectionUiState: StateFlow<MemoCollectionUiState> = actionStateHolder.uiState
    val editorSubmissionState = actionStateHolder.editorSubmissionState
    val rootDirectory: StateFlow<String?> = appConfigStateProvider.rootDirectory
    val imageDirectory: StateFlow<String?> = appConfigStateProvider.imageDirectory
    val imageMap: StateFlow<MediaLocations> = imageMapProvider.imageMap

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
        if (query.trim().isEmpty()) {
            _lastLoadedQueryInput.value = null
        }
    }

    fun onToggleSearchMode() {
        _searchMode.value =
            if (_searchMode.value == MemoSearchMode.Fulltext) {
                MemoSearchMode.Fuzzy
            } else {
                MemoSearchMode.Fulltext
            }
    }

    val onSortOptionSelected: (MemoSortOption) -> Unit = searchFilterController.onSortOptionSelected
    val onSortDirectionSelected: (Boolean) -> Unit = searchFilterController.onSortDirectionSelected
    val onStartDateSelected: (LocalDate?) -> Unit = searchFilterController.onStartDateSelected
    val onEndDateSelected: (LocalDate?) -> Unit = searchFilterController.onEndDateSelected
    val onHasTodoChanged: (Boolean?) -> Unit = searchFilterController.onHasTodoChanged
    val onHasAttachmentChanged: (Boolean?) -> Unit = searchFilterController.onHasAttachmentChanged
    val onHasUrlChanged: (Boolean?) -> Unit = searchFilterController.onHasUrlChanged
    val clearSearchFilter: () -> Unit = searchFilterController.clear

    fun deleteMemo(memo: Memo, anchoredAfterKey: String?) {
        actionStateHolder.actions.delete(memo, anchoredAfterKey)
    }

    fun onDeleteAnimationSettled(memoId: String) {
        exitAnimationRegistry.markExitAnimationSettled(memoId)
    }

    fun updateMemo(memo: Memo, newContent: String) {
        actionStateHolder.actions.updateMemo(memo, newContent)
    }

    suspend fun submitMemoUpdate(
        submissionId: MemoEditorSubmissionId,
        session: MemoEditSession,
        newContent: String,
    ): Boolean = actionStateHolder.actions.submitMemoUpdate(submissionId, session, newContent)

    fun toggleTodo(memo: Memo, actionSpan: com.lomo.domain.model.markdown.MarkdownSourceSpan) {
        actionStateHolder.actions.toggleTodo(memo, actionSpan)
    }

    fun saveImages(
        uris: List<android.net.Uri>,
        draftId: DraftId,
        onResult: (List<String>) -> Unit,
        onError: (() -> Unit)? = null,
    ) {
        actionStateHolder.actions.saveImages(uris, draftId, onResult, onError)
    }

    /** The draft identity this surface's media leases belong to. */
    internal val ownerDraftId: DraftId
        get() = actionStateHolder.actions.draftId

    /** Surfaces a non-mutation failure (e.g. editor open) on the shared error channel. */
    fun reportError(throwable: Throwable) {
        actionStateHolder.errors.report(throwable, "Failed to open memo")
    }

    fun clearError() {
        actionStateHolder.errors.clear()
    }

    val updateInputToolbarToolOrder: (List<String>) -> Unit = { toolIds ->
        viewModelScope.launch {
            appConfigUiCoordinator.updateInputToolbarToolOrder(toolIds)
        }
    }

    internal val snapshotBindings: SearchUiSnapshotBindings by lazy { buildSnapshotBindings() }

    internal val screenCommands =
        SearchScreenCommands(
            onQueryChanged = ::onSearchQueryChanged,
            onToggleSearchMode = ::onToggleSearchMode,
            onTodoClick = ::toggleTodo,
            onEditorOpenFailure = ::reportError,
            exitAnimationRegistry = exitAnimationRegistry,
            filterController = searchFilterController,
        )

    init {
        viewModelScope.launch {
            workspaceCoordinator.mount
                .map { it.admittedAuthority }
                .distinctUntilChanged()
                .filterNotNull()
                .collect {
                    try {
                        searchMemosPageUseCase.warmup()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        actionStateHolder.errors.report(error, "Failed to prepare search index")
                    }
                }
        }
    }
}

fun SearchViewModel.saveImage(
    uri: android.net.Uri,
    draftId: DraftId,
    onResult: (String) -> Unit,
    onError: (() -> Unit)? = null,
) {
    saveImages(
        uris = listOf(uri),
        draftId = draftId,
        onResult = { paths -> paths.firstOrNull()?.let(onResult) },
        onError = onError,
    )
}

private data class SearchQueryInput(
    val query: String,
    val filter: MemoListFilter,
    val mode: MemoSearchMode,
    val authority: WorkspaceAuthority,
)

private data class UiMappingInput(val root: String?, val img: String?, val map: MediaLocations) {
    fun sameForPaging(other: UiMappingInput): Boolean = root == other.root && img == other.img && map == other.map

    companion object {
        val EMPTY = UiMappingInput(null, null, MediaLocations())
    }
}
