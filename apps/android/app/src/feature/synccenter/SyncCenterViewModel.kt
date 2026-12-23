package com.lomo.app.feature.synccenter

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.feature.synccenter.SyncCenterLoadState.Ready
import com.lomo.domain.model.RemoteSyncCenterFailure
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.RemoteSyncCenterUseCase
import com.lomo.domain.usecase.RemoteSyncCenterUseCase.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SyncCenterViewModel(remoteSyncCenter: RemoteSyncCenterUseCase, private val dispatchers: DispatcherProvider) :
    ViewModel() {
    private val state = MutableStateFlow(SyncCenterUiState())
    private val ready get() = state.value.load as? Ready

    private var overviewJob: Job? = null
    private var detail: Job? = null
    private var nextPage: Job? = null
    private var resolution: Job? = null
    private var cancellation: Job? = null

    private val sessions: StateFlow<Session?> = remoteSyncCenter.sessions
        .onEach { owner ->
            if (owner?.generation != state.value.workspaceGeneration) reload(SyncCenterPane.Overview, owner)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)

    val uiState: StateFlow<SyncCenterUiState> = combine(sessions, state) { owner, screen ->
        if (owner != null && owner.generation == screen.workspaceGeneration && owner.isCurrent) {
            screen
        } else {
            SyncCenterUiState(isListDetail = screen.isListDetail)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), SyncCenterUiState())

    val onIntent: (SyncCenterIntent) -> Unit = { intent ->
        when (intent) {
            SyncCenterIntent.Refresh -> reload(state.value.pane, sessions.value)
            SyncCenterIntent.LoadMoreConflicts -> loadMore()
            is SyncCenterIntent.SelectConflict -> select(intent.path)
            SyncCenterIntent.ClearSelection -> clearSelection()
            is SyncCenterIntent.SetResolutionKind -> updateReady { choose(intent.path, intent.kind) }
            is SyncCenterIntent.SetMergedDraft -> updateReady { edit(intent.path, intent.draft) }
            SyncCenterIntent.ApplyResolutions -> applyChoices()
            SyncCenterIntent.NavigateOverview -> navigate(SyncCenterPane.Overview)
            SyncCenterIntent.NavigateConflicts -> navigate(SyncCenterPane.Conflicts)
            SyncCenterIntent.NavigateRecovery -> navigate(SyncCenterPane.Recovery)
            is SyncCenterIntent.SetListDetail -> state.update { it.resized(intent.isListDetail) }
            SyncCenterIntent.CancelSession -> cancelSession()
        }
    }

    private fun navigate(pane: SyncCenterPane) {
        state.update { it.copy(pane = pane) }
    }

    private inline fun updateReady(transform: Ready.() -> Ready) {
        state.update { current ->
            val loaded = current.load as? Ready ?: return@update current
            current.copy(load = loaded.transform())
        }
    }

    private fun reload(pane: SyncCenterPane, owner: Session?) {
        overviewJob?.cancel()
        detail?.cancel()
        nextPage?.cancel()
        resolution?.cancel()
        cancellation?.cancel()
        val load = if (owner == null) SyncCenterLoadState.Idle else SyncCenterLoadState.Loading
        state.update { it.copy(workspaceGeneration = owner?.generation, pane = pane, load = load) }
        overviewJob = request(
            owner = owner,
            read = { Ready(overview(), conflicts()) },
            onError = { message -> state.update { it.copy(load = SyncCenterLoadState.Failed(message)) } },
        ) { loaded -> state.update { it.copy(load = loaded) } }
    }

    private fun loadMore() {
        val current = ready ?: return
        if (current.conflictPage.nextCursor == null || current.isResolving || nextPage?.isActive == true) return
        nextPage = request(read = { conflicts(current.conflictPage) }) { page ->
            updateReady { append(page) }
        }
    }

    private fun cancelSession() {
        if (ready?.run { overview.session.canCancel } != true || cancellation?.isActive == true) return
        cancellation = request(read = { cancel() }) { progress ->
            updateReady { copy(overview = overview.copy(session = progress), lastError = null) }
        }
    }

    private fun select(path: String) {
        val loaded = ready ?: return
        val item = loaded.conflictPage.items.firstOrNull { it.path == path } ?: return
        detail?.cancel()
        state.update {
            it.copy(
                pane = if (it.isListDetail) SyncCenterPane.Conflicts else SyncCenterPane.ConflictDetail,
                load = loaded.copy(
                    selectedPath = path,
                    isLoadingDetail = item.isBinary || item.isMarkdown,
                    lastError = null,
                ),
            )
        }
        detail = when {
            item.isMarkdown -> request(
                read = { markdown(item, loaded.mergedDrafts[path]) },
                onError = ::detailFailed,
            ) { facts ->
                updateReady {
                    copy(markdownDetailByPath = markdownDetailByPath.putting(path, facts), isLoadingDetail = false)
                }
            }

            item.isBinary -> request(read = { binary(item) }, onError = ::detailFailed) { facts ->
                updateReady {
                    copy(binaryDetailByPath = binaryDetailByPath.putting(path, facts), isLoadingDetail = false)
                }
            }

            else -> null
        }
    }

    private fun detailFailed(message: String) {
        updateReady { copy(isLoadingDetail = false, lastError = message) }
    }

    private fun clearSelection() {
        detail?.cancel()
        updateReady { copy(selectedPath = null, isLoadingDetail = false) }
        navigate(SyncCenterPane.Conflicts)
    }

    private fun applyChoices() {
        val loaded = ready ?: return
        if (loaded.isResolving) return
        val choices = buildResolutions(loaded)
        if (choices.isEmpty()) {
            updateReady { copy(lastError = "no_resolutions_selected") }
            return
        }
        nextPage?.cancel()
        updateReady { copy(isResolving = true, lastError = null) }
        resolution = request(
            read = { resolve(loaded.conflictPage.conflictRevision, choices) },
            onError = { message -> updateReady { copy(isResolving = false, lastError = message) } },
        ) { result ->
            updateReady { resolved(result) }
            if (ready?.selectedPath == null) {
                detail?.cancel()
                if (!state.value.isListDetail) navigate(SyncCenterPane.Conflicts)
            }
        }
    }

    private fun <T> request(
        owner: Session? = sessions.value,
        read: suspend Session.() -> T,
        onError: (String) -> Unit = { message -> updateReady { copy(lastError = message) } },
        publish: (T) -> Unit,
    ): Job? {
        if (owner == null) return null
        return viewModelScope.launch {
            val result = try {
                withContext(dispatchers.io) { owner.read() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                if (owner.isCurrent) onError(failureMessage(error))
                return@launch
            }
            if (owner.isCurrent) publish(result)
        }
    }
}

private fun failureMessage(error: Exception): String = when (error) {
    is RemoteSyncCenterFailure -> "${error.category}:${error.code}"
    else -> error.message ?: error::class.simpleName ?: "unknown_error"
}
