package com.lomo.app.feature.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import com.lomo.app.ExternalAppCommand
import com.lomo.app.ExternalAppCommandStatus
import com.lomo.app.ExternalAppCommandStore
import com.lomo.app.ExternalAppCommandTerminalResult
import com.lomo.app.feature.common.EditableMemoCollectionDependencies
import com.lomo.app.feature.common.MemoCollectionActions
import com.lomo.app.feature.common.PendingUiEvent
import com.lomo.app.feature.common.UiEventEnqueueResult
import com.lomo.app.feature.common.UiEventQueueCoordinator
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.newMemoOperationId
import com.lomo.app.feature.common.reportUserFailure
import com.lomo.app.feature.memo.MemoEditorSubmissionId
import com.lomo.app.feature.preferences.AppPreferencesState
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.RecoveryDiagnosticReport
import com.lomo.domain.model.ReminderMarker
import com.lomo.domain.model.canRebuildDerivedIndex
import com.lomo.domain.usecase.MainMemoListQueryUseCase
import com.lomo.domain.usecase.MarkReminderDoneUseCase
import com.lomo.ui.component.common.EnterAnimationRegistry
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference

private const val MANUAL_REFRESH_TIMEOUT_MILLIS = 30_000L

/** Collaborators of the main screen. */
class MainViewModelDependencies(
    val mainMemoListQueryUseCase: MainMemoListQueryUseCase,
    val sidebarStateHolder: MainSidebarStateHolder,
    val versionHistoryCoordinator: MainVersionHistoryCoordinator,
    val galleryImages: com.lomo.app.feature.gallery.GalleryImageProjection,
    val workspaceCoordinator: MainWorkspaceCoordinator,
    val completeReminder: MarkReminderDoneUseCase,
    val dispatcherProvider: com.lomo.domain.usecase.DispatcherProvider,
    val externalAppCommandStore: ExternalAppCommandStore,
)

class MainViewModel(notes: EditableMemoCollectionDependencies, dependencies: MainViewModelDependencies) : ViewModel() {
    private val diagnostics = notes.diagnostics
    private val mainMemoListQueryUseCase = dependencies.mainMemoListQueryUseCase
    private val appConfigStateProvider = notes.appConfigStateProvider
    private val appConfigUiCoordinator = notes.appConfigUiCoordinator
    private val sidebarStateHolder = dependencies.sidebarStateHolder
    private val versionHistoryCoordinator = dependencies.versionHistoryCoordinator
    private val memoUiMapper = notes.memoUiMapper
    private val imageMapProvider = notes.imageMapProvider
    private val edits = notes.edits
    private val toggleMemoCheckboxUseCase = notes.toggleMemoCheckboxUseCase
    private val workspaceCoordinator = dependencies.workspaceCoordinator
    private val completeReminder = dependencies.completeReminder
    private val dispatcherProvider = dependencies.dispatcherProvider
    private val externalAppCommandStore = dependencies.externalAppCommandStore
    private val _errorMessage = MutableStateFlow<String?>(null)
    private val collectionActions =
        MemoCollectionActions(
            diagnostics = diagnostics,
            scope = viewModelScope,
            mapToUiModel = { memo ->
                memoUiMapper.mapToUiModel(
                    memo = memo,
                    rootPath = rootDirectory.value,
                    imagePath = imageDirectory.value,
                    imageMap = imageMap.value,
                )
            },
        )

    val errorMessage: StateFlow<String?> =
        combine(collectionActions.errorMessage, _errorMessage) { collectionError, mainError ->
            mainError ?: collectionError
        }.stateIn(viewModelScope, appWhileSubscribed(), null)

    val isSyncing: StateFlow<Boolean> =
        mainMemoListQueryUseCase
            .isSyncing()
            .stateIn(viewModelScope, appWhileSubscribed(), false)

    private val refreshMutex = Mutex()
    private val lastFocusReanchorId = AtomicReference<String?>(null)
    private val manualRefreshInProgress = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> =
        manualRefreshInProgress.asStateFlow()

    val searchQuery: StateFlow<String> = sidebarStateHolder.searchQuery
    val memoListFilterController = sidebarStateHolder.filterController
    val memoListFilter: StateFlow<MemoListFilter> = sidebarStateHolder.memoListFilter

    sealed interface MainScreenState {
        data object Loading : MainScreenState

        data object NoDirectory : MainScreenState

        data object OpeningEngine : MainScreenState

        data class ReadOnlyRecovery(
            val code: String,
            val canRebuildDerivedIndex: Boolean,
            val hasRecoveryTarget: Boolean,
            val retainedProjection: Boolean = false,
        ) : MainScreenState

        data object Ready : MainScreenState
    }

    // Shared content is modeled as pending events with explicit consume semantics.
    sealed interface SharedContent {
        data class Text(val content: String) : SharedContent
    }

    private val sharedContentQueue = UiEventQueueCoordinator<SharedContent>()
    val sharedContentEvents: StateFlow<List<PendingUiEvent<SharedContent>>> = sharedContentQueue.events

    private val pendingSharedImageQueue = UiEventQueueCoordinator<android.net.Uri>()
    val pendingSharedImageEvents: StateFlow<List<PendingUiEvent<android.net.Uri>>> = pendingSharedImageQueue.events

    sealed interface AppAction {
        data class OpenMemo(val memoId: String) : AppAction

        data class FocusMemo(val memoId: String) : AppAction

        data class QuoteMemo(val quote: com.lomo.app.feature.memo.PendingMemoQuote) : AppAction
    }

    private val appActionQueue = UiEventQueueCoordinator<AppAction>()
    val appActionEvents: StateFlow<List<PendingUiEvent<AppAction>>> = appActionQueue.events
    val externalAppCommands: StateFlow<List<ExternalAppCommand>> = externalAppCommandStore.commands
    private val pendingNewMemoCreationCoordinator = PendingNewMemoCreationCoordinator()
    private val pendingNewMemoCreationQueue =
        UiEventQueueCoordinator<PendingNewMemoCreationRequest>(maxSize = 1)
    internal val pendingNewMemoCreationEvents: StateFlow<List<PendingUiEvent<PendingNewMemoCreationRequest>>> =
        pendingNewMemoCreationQueue.events

    val deletingMemoIds: StateFlow<Set<String>> = collectionActions.deletingMemoIds
    val exitAnimationRegistry = collectionActions.exitAnimationRegistry

    val enterAnimationRegistry = EnterAnimationRegistry()

    private val _hasResolvedInitialRoot = MutableStateFlow(false)
    private val _rootDirectory = MutableStateFlow<String?>(null)
    val rootDirectory: StateFlow<String?> = _rootDirectory.asStateFlow()

    val imageDirectory: StateFlow<String?> = appConfigStateProvider.imageDirectory

    val imageMap: StateFlow<MediaLocations> = imageMapProvider.imageMap
    val imageLocationState: StateFlow<com.lomo.domain.model.ImageLocationSnapshot> = imageMapProvider.state

    val voiceDirectory: StateFlow<String?> = appConfigStateProvider.voiceDirectory

    private val memoListStateHolder =
        MainMemoListStateHolder(
            MainMemoListStateHolderDependencies(
                scope = viewModelScope,
                mainMemoListQueryUseCase = mainMemoListQueryUseCase,
                memoUiMapper = memoUiMapper,
                galleryImages = dependencies.galleryImages,
                searchQuery = searchQuery,
                memoListFilter = memoListFilter,
                mount = workspaceCoordinator.mount,
                rootDirectory = rootDirectory,
                imageDirectory = imageDirectory,
                imageMap = imageMap,
                dispatcherProvider = dispatcherProvider,
            ),
        )

    val mount: StateFlow<com.lomo.domain.model.WorkspaceMount> = workspaceCoordinator.mount

    /**
     * The Activity's explicit engine start request. Native acquisition is only ever triggered by a
     * workspace-needing host, never by Application.onCreate or a transient tile/widget wake.
     */
    fun requestEngineStart() {
        viewModelScope.launch(dispatcherProvider.io) {
            workspaceCoordinator.requestEngineStart()
        }
    }
    private val diagnosticExportQueue = UiEventQueueCoordinator<RecoveryDiagnosticReport>()
    val diagnosticExports: StateFlow<List<PendingUiEvent<RecoveryDiagnosticReport>>> =
        diagnosticExportQueue.events
    val consumeDiagnosticExport: (Long) -> Unit = diagnosticExportQueue::consume

    val uiState: StateFlow<MainScreenState> =
        combine(
            _hasResolvedInitialRoot,
            rootDirectory,
            workspaceCoordinator.mount,
        ) { hasResolvedInitialRoot, directory, mount ->
            val readiness = mount.readiness
            val authority = mount.authority
            when {
                !hasResolvedInitialRoot -> MainScreenState.Loading

                readiness is EngineReadiness.ReadOnlyRecovery ->
                    MainScreenState.ReadOnlyRecovery(
                        code = readiness.code,
                        canRebuildDerivedIndex = readiness.canRebuildDerivedIndex(),
                        hasRecoveryTarget = mount.location != null || readiness.retryLocation != null,
                        retainedProjection = mount.admitsProjectionReads,
                    )

                readiness is EngineReadiness.Opening || readiness is EngineReadiness.ShuttingDown ->
                    MainScreenState.OpeningEngine

                directory == null -> MainScreenState.NoDirectory

                authority == null -> MainScreenState.OpeningEngine

                mount.admitsProjectionReads ->
                    MainScreenState.Ready

                else -> MainScreenState.OpeningEngine
            }
        }.stateIn(
            viewModelScope,
            appWhileSubscribed(),
            MainScreenState.Loading,
        )

    val pagedUiMemos: Flow<PagingData<MemoUiModel>> = memoListStateHolder.pagedUiMemos

    val galleryPagedUiItems: Flow<PagingData<com.lomo.app.feature.gallery.GalleryUiItem>> =
        memoListStateHolder.galleryPagedUiItems

    internal fun galleryReelPagedUiItems(anchorMemoId: String, scope: kotlinx.coroutines.CoroutineScope) =
        memoListStateHolder.galleryReelPagedUiItems(anchorMemoId, scope)

    suspend fun prefetchVisiblePreviews(memos: List<com.lomo.domain.model.Memo>) {
        memoUiMapper.prefetchPreviews(memos)
    }

    init {
        viewModelScope.launch {
            workspaceCoordinator.mount.map { it.admittedAuthority?.generation }
                .distinctUntilChanged()
                .drop(1)
                .collect { versionHistoryCoordinator.hide() }
        }
        viewModelScope.launch {
            var lastRecordedRecovery: EngineReadiness.ReadOnlyRecovery? = null
            workspaceCoordinator.mount
                .filter { it.readiness !is EngineReadiness.Opening }
                .collect { mount ->
                    updateRootDirectoryUiState(mount.location?.raw)
                    val recovery = mount.readiness as? EngineReadiness.ReadOnlyRecovery
                    if (recovery == null) {
                        lastRecordedRecovery = null
                    } else if (recovery != lastRecordedRecovery) {
                        lastRecordedRecovery = recovery
                        diagnostics.record(
                            com.lomo.domain.model.EngineDiagnosticEvent.Rejected(
                                label = "workspace.mount",
                                durationMillis = null,
                                failure =
                                com.lomo.domain.model.EngineCommandFailure(
                                    category = recovery.category,
                                    code = recovery.code,
                                    retryDisposition = recovery.retryDisposition,
                                    operationId = null,
                                    jobId = null,
                                    diagnostic = recovery.diagnostic,
                                    workspaceStage = recovery.workspaceStage,
                                ),
                            ),
                        )
                    }
                }
        }

        viewModelScope.launch {
            appConfigStateProvider.preferencesCorruptionNotice.collect { notice ->
                if (notice != null) {
                    _errorMessage.value =
                        "Settings storage was corrupted and rebuilt with defaults; " +
                        "the original file was kept as ${notice.quarantinedFileName}"
                    appConfigStateProvider.acknowledgeCorruptionNotice()
                }
            }
        }
    }

    val appPreferences: StateFlow<AppPreferencesState> = appConfigStateProvider.appPreferences

    val appLockEnabled: StateFlow<Boolean?> = appConfigStateProvider.appLockEnabled

    val versionHistoryState: StateFlow<MainVersionHistoryState> = versionHistoryCoordinator.state

    val handleSharedText: (String) -> Unit = { text ->
        enqueueUiCommand(sharedContentQueue, SharedContent.Text(text))
    }

    val handleSharedImage: (android.net.Uri) -> Unit = { uri ->
        enqueueUiCommand(pendingSharedImageQueue, uri)
    }

    val consumeSharedContentEvent: (Long) -> Unit = { eventId ->
        sharedContentQueue.consume(eventId)
    }

    val consumePendingSharedImageEvent: (Long) -> Unit = { eventId ->
        pendingSharedImageQueue.consume(eventId)
    }

    val requestOpenMemo: (String) -> Unit = { memoId ->
        if (memoId.isNotBlank()) {
            enqueueUiCommand(appActionQueue, AppAction.OpenMemo(memoId))
        }
    }

    val requestFocusMemoInDefaultMainList: (String) -> Unit = { memoId ->
        if (memoId.isNotBlank()) {
            sidebarStateHolder.clearAll()
            enqueueUiCommand(appActionQueue, AppAction.FocusMemo(memoId))
        }
    }

    val requestQuoteMemo: (com.lomo.app.feature.memo.PendingMemoQuote) -> Unit = { quote ->
        enqueueUiCommand(appActionQueue, AppAction.QuoteMemo(quote))
    }

    /**
     * Restore a saved main-list session through the single session owner. Query and filter land
     * before the caller applies the saved viewport anchor.
     */
    internal fun restoreMainListSession(query: String, filter: MemoListFilter) {
        sidebarStateHolder.restoreSession(query, filter)
    }

    val consumeAppActionEvent: (Long) -> Unit = { eventId ->
        appActionQueue.consume(eventId)
    }

    val updateExternalAppCommandStatus: (String, ExternalAppCommandStatus) -> Unit = { commandId, status ->
        externalAppCommandStore.updateStatus(commandId = commandId, status = status)
    }

    val completeExternalAppCommand: (String, ExternalAppCommandTerminalResult) -> Unit = { commandId, result ->
        externalAppCommandStore.complete(commandId = commandId, result = result)
    }

    val expireExternalAppCommands: (Long) -> List<String> = externalAppCommandStore::expire

    val requestQuickBallRecording: (String) -> Unit = { failureMessage ->
        val now = System.currentTimeMillis()
        val command = ExternalAppCommand(
            id = java.util.UUID.randomUUID().toString(),
            action = com.lomo.app.ExternalAppCommandAction.StartRecording,
            source = com.lomo.app.ExternalAppCommandSource.QuickBall,
            status = ExternalAppCommandStatus.Pending,
            createdAtMillis = now,
            expiresAtMillis = now + com.lomo.app.EXTERNAL_APP_COMMAND_TTL_MILLIS,
        )
        try {
            val accepted = externalAppCommandStore.enqueue(command, now)
            if (accepted == null) {
                _errorMessage.value = failureMessage
            }
        } catch (error: Exception) {
            _errorMessage.value = diagnostics.reportUserFailure("request.recording", error, failureMessage)
        }
    }

    internal fun requestPendingNewMemoCreation(
        submissionId: MemoEditorSubmissionId,
        content: String,
        timestampMillis: Long? = null,
    ): Boolean {
        if (pendingNewMemoCreationQueue.events.value.isNotEmpty()) {
            return false
        }
        val request = pendingNewMemoCreationCoordinator
            .submit(
                submissionId = submissionId,
                content = content,
                timestampMillis = timestampMillis,
            )
            ?: return false
        if (enqueueUiCommand(pendingNewMemoCreationQueue, request)) return true
        pendingNewMemoCreationCoordinator.cancel(request.requestId)
        return false
    }

    internal val consumePendingNewMemoCreationEvent: (Long) -> PendingNewMemoCreationRequest? =
        consumeEvent@{ eventId ->
            val event =
                pendingNewMemoCreationQueue.events.value.firstOrNull { pending -> pending.id == eventId }
                    ?: return@consumeEvent null
            pendingNewMemoCreationQueue.consume(eventId)
            pendingNewMemoCreationCoordinator.consume(event.payload.requestId) ?: event.payload
        }

    internal val cancelPendingNewMemoCreationEvent: (Long) -> Unit =
        cancelEvent@{ eventId ->
            val event =
                pendingNewMemoCreationQueue.events.value.firstOrNull { pending -> pending.id == eventId }
                    ?: return@cancelEvent
            pendingNewMemoCreationQueue.consume(eventId)
            pendingNewMemoCreationCoordinator.cancel(event.payload.requestId)
        }

    val onSearch: (String) -> Unit = { query ->
        sidebarStateHolder.updateSearchQuery(query)
    }

    val refresh: suspend () -> Unit = refresh@{
        if (!refreshMutex.tryLock()) return@refresh
        manualRefreshInProgress.value = true
        try {
            withContext(dispatcherProvider.io) {
                try {
                    withTimeout(MANUAL_REFRESH_TIMEOUT_MILLIS) {
                        workspaceCoordinator.refreshMemos()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    handleRefreshFailure(throwable = error, fallbackMessage = "Failed to refresh memos")
                }
            }
        } finally {
            refreshMutex.unlock()
            manualRefreshInProgress.value = false
        }
    }

    val observeMemoUiModel: (String) -> Flow<MemoUiModel?> = memoListStateHolder::observeMemoUiModel

    val resolveMemoById: suspend (String) -> Memo? = { memoId ->
        withContext(dispatcherProvider.io) {
            mainMemoListQueryUseCase.getMemoById(memoId)
        }
    }

    val resolveDefaultMainListIndex: suspend (String) -> Int? = { memoId ->
        withContext(dispatcherProvider.io) {
            val rank = mainMemoListQueryUseCase.rankInDefaultMainList(memoId)
            if (rank != null && lastFocusReanchorId.getAndSet(memoId) != memoId) {
                mainMemoListQueryUseCase.reanchorMainListToIdentity(memoId)
            }
            rank
        }
    }

    fun clearMainListFocusReanchor() {
        lastFocusReanchorId.set(null)
    }

    /**
     * Engine-evaluated rank of a committed memo under the session's live query/filter.
     * The new-memo reveal pipeline uses this to decide whether the created memo can ever be
     * the visible head — a memo the active spec does not admit, or one that ranks behind
     * pinned/older rows, must not trigger the bounded new-head wait.
     */
    internal suspend fun rankInActiveMainListQuery(memoId: String): Int? = withContext(dispatcherProvider.io) {
        mainMemoListQueryUseCase.rankInMainListQuery(
            spec =
            MemoQuerySpec.fromFilter(
                queryText = sidebarStateHolder.searchQuery.value,
                filter = sidebarStateHolder.memoListFilter.value,
            ),
            id = memoId,
        )
    }

    val deleteMemo: (Memo, String?) -> Unit = { memo, anchoredAfterKey ->
        collectionActions.removeRow(
            memo,
            anchoredAfterKey,
            "Failed to delete memo",
            mutation = edits::delete,
        )
    }

    internal fun onPagedDeleteAnimationSettled(memoId: String) {
        exitAnimationRegistry.markExitAnimationSettled(memoId)
        exitAnimationRegistry.markExitSourceAbsent(memoId)
    }

    val markReminderDone: (String, String) -> Unit = { memoId, reminderId ->
        viewModelScope.launch(dispatcherProvider.io) {
            try {
                completeReminder(memoId, reminderId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _errorMessage.value = diagnostics.reportUserFailure(
                    "reminder.complete",
                    error,
                    "Failed to mark reminder done",
                )
            }
        }
    }

    val setMemoPinned: (Memo, Boolean) -> Unit = { memo, pinned ->
        viewModelScope.launch(dispatcherProvider.io) {
            try {
                edits.setPinned(memo.id, pinned, newMemoOperationId())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _errorMessage.value = diagnostics.reportUserFailure("memo.pin", error, "Failed to update pin status")
            }
        }
    }

    val updateMemo: (Memo, com.lomo.domain.model.markdown.MarkdownSourceSpan) -> Unit = { memo, actionSpan ->
        collectionActions.launchMutation("Failed to update todo") { toggleMemoCheckboxUseCase(memo, actionSpan) }
    }

    val loadVersionHistory: (Memo) -> Unit = { memo ->
        viewModelScope.launch(dispatcherProvider.io) {
            try {
                versionHistoryCoordinator.load(memo)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Failed to load version history")
                _errorMessage.value = diagnostics.reportUserFailure(
                    "history.load",
                    error,
                    "Failed to load version history",
                )
            }
        }
    }

    val loadMoreVersionHistory: () -> Unit = {
        viewModelScope.launch(dispatcherProvider.io) {
            try {
                versionHistoryCoordinator.loadMore()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _errorMessage.value = diagnostics.reportUserFailure(
                    "history.load_more",
                    error,
                    "Failed to load more version history",
                )
            }
        }
    }

    val restoreVersion: (Memo, MemoRevision) -> Unit = { memo, version ->
        viewModelScope.launch(dispatcherProvider.io) {
            try {
                versionHistoryCoordinator.restore(memo, version)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _errorMessage.value = diagnostics.reportUserFailure(
                    "history.restore",
                    error,
                    "Failed to restore version",
                )
            }
        }
    }

    val dismissVersionHistory: () -> Unit = {
        versionHistoryCoordinator.hide()
    }

    val updateInputToolbarToolOrder: (List<String>) -> Unit = { toolIds ->
        viewModelScope.launch {
            appConfigUiCoordinator.updateInputToolbarToolOrder(toolIds)
        }
    }

    val clearError: () -> Unit = {
        collectionActions.clearError()
        _errorMessage.value = null
    }

    private fun updateRootDirectoryUiState(directory: String?) {
        _rootDirectory.value = directory
        _hasResolvedInitialRoot.value = true
    }

    val retryEngineOpen: () -> Unit = {
        viewModelScope.launch {
            try {
                val currentMount = workspaceCoordinator.mount.value
                val recovery = currentMount.readiness as? EngineReadiness.ReadOnlyRecovery
                val location = (currentMount.location ?: recovery?.retryLocation)?.raw
                if (location == null) {
                    _errorMessage.value = "No workspace location is available to retry opening the engine"
                } else {
                    workspaceCoordinator.openWorkspace(location)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Engine reopen failed")
                _errorMessage.value = diagnostics.reportUserFailure(
                    "workspace.retry",
                    error,
                    "Failed to reopen workspace",
                )
            }
        }
    }

    val rebuildDerivedIndex: () -> Unit = {
        viewModelScope.launch(dispatcherProvider.io) {
            try {
                workspaceCoordinator.rebuildDerivedIndex()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Derived index rebuild failed")
                _errorMessage.value = diagnostics.reportUserFailure(
                    "workspace.rebuild_index",
                    error,
                    "Failed to rebuild the derived index",
                )
            }
        }
    }

    val exportRecoveryDiagnostics: () -> Unit = {
        viewModelScope.launch(dispatcherProvider.io) {
            try {
                val report = workspaceCoordinator.createRecoveryDiagnosticReport()
                enqueueUiCommand(diagnosticExportQueue, report)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Recovery diagnostic export failed")
                _errorMessage.value = diagnostics.reportUserFailure(
                    "workspace.export_diagnostics",
                    error,
                    "Failed to prepare recovery diagnostics",
                )
            }
        }
    }

    private fun <T> enqueueUiCommand(queue: UiEventQueueCoordinator<T>, payload: T): Boolean =
        when (queue.enqueue(payload)) {
            is UiEventEnqueueResult.Accepted -> true

            is UiEventEnqueueResult.Rejected -> {
                _errorMessage.value = "Too many pending actions. Complete an earlier action and try again."
                false
            }
        }

    private fun handleRefreshFailure(throwable: Throwable, fallbackMessage: String) {
        when (throwable) {
            is kotlinx.coroutines.CancellationException -> throw throwable

            is com.lomo.domain.usecase.SyncConflictException ->
                timber.log.Timber.w(
                    "Remote sync conflict requires Sync Center: %d file(s)",
                    throwable.conflicts.files.size,
                )

            else -> _errorMessage.value = diagnostics.reportUserFailure("memo.refresh", throwable, fallbackMessage)
        }
    }

    // processMemoContent moved to MemoUiMapper

    internal val versionHistoryEffectBindings: MainVersionHistoryEffectBindings by lazy {
        buildVersionHistoryEffectBindings()
    }

    internal val hostBindings: MainHostBindings by lazy {
        buildMainHostBindings()
    }
}

data class MemoUiModel(
    val memo: Memo,
    val processedContent: String,
    val renderDocument: com.lomo.domain.model.markdown.MarkdownRenderDocument,
    val presentationPlan: com.lomo.ui.component.markdown.MarkdownIrPresentationPlan =
        com.lomo.ui.component.markdown.buildMarkdownIrPresentationPlan(
            document = renderDocument,
            policy = com.lomo.ui.component.markdown.MarkdownPresentationPolicy.MEMO_CARD,
        ),
    val tags: ImmutableList<String>,
    val imageUrls: ImmutableList<String> = persistentListOf(),
    val shouldShowExpand: Boolean = false,
    val collapsedSummary: String = "",
    val reminders: ImmutableList<ReminderMarker> = persistentListOf(),
)
