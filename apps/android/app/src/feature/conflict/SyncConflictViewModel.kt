package com.lomo.app.feature.conflict

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.SyncConflictResolution
import com.lomo.domain.model.SyncConflictResolutionChoice
import com.lomo.domain.model.SyncConflictSet
import com.lomo.domain.model.SyncReviewResolutionChoice
import com.lomo.domain.model.SyncReviewSession
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.RemoteSyncConflictDialogUseCase
import com.lomo.domain.usecase.SyncReviewResolutionUseCase
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Original conflict/review dialog ViewModel.
 *
 * Remote conflicts resolve only through [RemoteSyncConflictDialogUseCase] (Rust expected-revision).
 * Review (Sync Inbox) remains on [SyncReviewResolutionUseCase].
 */
// behavior-contract: session-facade-ok: wraps remote/review conflict dialog session, not a screen list machine
class SyncConflictViewModel(
    private val remoteSyncConflictDialogUseCase: RemoteSyncConflictDialogUseCase,
    private val syncReviewResolutionUseCase: SyncReviewResolutionUseCase,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : ViewModel() {
    private val _state = MutableStateFlow<SyncConflictDialogState>(SyncConflictDialogState.Hidden)
    val state: StateFlow<SyncConflictDialogState> = _state.asStateFlow()

    private var openRemoteSession: RemoteSyncConflictDialogUseCase.OpenSession? = null

    /**
     * Open dialog from a Rust-backed open session (preferred production path).
     */
    fun showRemoteConflictSession(session: RemoteSyncConflictDialogUseCase.OpenSession) {
        openRemoteSession = session
        _state.value =
            SyncConflictDialogState.Showing(
                conflictSet = session.conflictSet,
                perFileChoices = buildSuggestedChoices(session.conflictSet),
                expandedFilePath = null,
                isResolving = false,
            )
    }

    /**
     * Open dialog with a presentation [SyncConflictSet] only when a remote session is already
     * bound (or for review-less host tests that inject resolve via session later). Prefer
     * [showRemoteConflictSession].
     */
    fun showConflictDialog(conflictSet: SyncConflictSet) {
        // Preserve presentation-only show for tests/legacy event payloads that carry bodies.
        // Resolve still requires [openRemoteSession]; without it apply fails closed to non-resolving.
        _state.value =
            SyncConflictDialogState.Showing(
                conflictSet = conflictSet,
                perFileChoices = buildSuggestedChoices(conflictSet),
                expandedFilePath = null,
                isResolving = false,
            )
    }

    fun showReviewDialog(review: SyncReviewSession) {
        openRemoteSession = null
        val blockedPaths = review.blockedPaths()
        _state.value =
            SyncConflictDialogState.ReviewShowing(
                reviewSession = review,
                perItemChoices = buildReviewSuggestedChoices(review, blockedPaths),
                blockedPaths = blockedPaths,
                expandedFilePath = null,
                isResolving = false,
            )
    }

    fun dismiss() {
        openRemoteSession = null
        _state.value = SyncConflictDialogState.Hidden
    }

    fun setFileChoice(path: String, choice: SyncConflictResolutionChoice) {
        _state.update { current ->
            if (current is SyncConflictDialogState.Showing) {
                current.copy(perFileChoices = (current.perFileChoices + (path to choice)).toImmutableMap())
            } else {
                current
            }
        }
    }

    fun setReviewItemChoice(path: String, choice: SyncReviewResolutionChoice) {
        _state.update { current ->
            if (current is SyncConflictDialogState.ReviewShowing && path !in current.blockedPaths) {
                current.copy(perItemChoices = (current.perItemChoices + (path to choice)).toImmutableMap())
            } else {
                current
            }
        }
    }

    fun setAllChoices(choice: SyncConflictResolutionChoice) {
        _state.update { current ->
            if (current is SyncConflictDialogState.Showing) {
                val allChoices =
                    current.conflictSet.files
                        .associate { it.relativePath to choice }
                        .toImmutableMap()
                current.copy(perFileChoices = allChoices)
            } else {
                current
            }
        }
    }

    fun setAllReviewItemChoices(choice: SyncReviewResolutionChoice) {
        _state.update { current ->
            if (current is SyncConflictDialogState.ReviewShowing) {
                val allChoices =
                    current.reviewSession.items
                        .filterNot { it.relativePath in current.blockedPaths }
                        .associate { it.relativePath to choice }
                        .toImmutableMap()
                current.copy(perItemChoices = allChoices)
            } else {
                current
            }
        }
    }

    fun acceptSuggestedChoices() {
        _state.update { current ->
            when (current) {
                is SyncConflictDialogState.Showing ->
                    current.copy(
                        perFileChoices =
                        (current.perFileChoices + buildSuggestedChoices(current.conflictSet)).toImmutableMap(),
                    )

                is SyncConflictDialogState.ReviewShowing ->
                    current.copy(
                        perItemChoices =
                        (
                            current.perItemChoices +
                                buildReviewSuggestedChoices(current.reviewSession, current.blockedPaths)
                            ).toImmutableMap(),
                    )

                SyncConflictDialogState.Hidden -> current
            }
        }
    }

    fun toggleExpandedFile(path: String) {
        _state.update { current ->
            when (current) {
                is SyncConflictDialogState.Showing ->
                    current.copy(expandedFilePath = if (current.expandedFilePath == path) null else path)

                is SyncConflictDialogState.ReviewShowing ->
                    current.copy(expandedFilePath = if (current.expandedFilePath == path) null else path)

                SyncConflictDialogState.Hidden -> current
            }
        }
    }

    fun applyResolution() {
        val current = _state.value
        if (current == SyncConflictDialogState.Hidden || current.isResolving()) return

        _state.value = current.withResolving(true)

        viewModelScope.launch {
            runSuspendCatching {
                when (current) {
                    is SyncConflictDialogState.Showing -> {
                        val session = openRemoteSession
                        if (session == null) {
                            // Fail closed: no dual-stack Kotlin engine resolve without Rust session.
                            _state.value = current.copy(isResolving = false)
                            return@runSuspendCatching
                        }
                        _state.value =
                            withContext(dispatcherProvider.io) {
                                resolveRemoteConflictDialogState(
                                    current = current,
                                    session = session,
                                    useCase = remoteSyncConflictDialogUseCase,
                                    onSessionUpdated = { openRemoteSession = it },
                                )
                            }
                    }

                    is SyncConflictDialogState.ReviewShowing ->
                        _state.value =
                            withContext(dispatcherProvider.io) {
                                resolveReviewDialogState(
                                    current = current,
                                    useCase = syncReviewResolutionUseCase,
                                )
                            }

                    SyncConflictDialogState.Hidden -> Unit
                }
            }.onFailure { throwable ->
                _state.update { state ->
                    when (state) {
                        is SyncConflictDialogState.Showing -> state.copy(isResolving = false)
                        is SyncConflictDialogState.ReviewShowing -> state.copy(isResolving = false)
                        SyncConflictDialogState.Hidden -> state
                    }
                }
            }
        }
    }

    internal val batchApplySafeAutoResolve: () -> Unit = {
        var applied = false
        _state.update { current ->
            when (current) {
                is SyncConflictDialogState.Showing ->
                    current.safeAutoResolveChoices()?.let { choices ->
                        applied = true
                        current.copy(perFileChoices = (current.perFileChoices + choices).toImmutableMap())
                    } ?: current

                is SyncConflictDialogState.ReviewShowing ->
                    current.safeAutoResolveChoices()?.let { choices ->
                        val allowed = choices.filterKeys { path -> path !in current.blockedPaths }
                        applied = true
                        current.copy(perItemChoices = (current.perItemChoices + allowed).toImmutableMap())
                    } ?: current

                SyncConflictDialogState.Hidden -> current
            }
        }
        if (applied) {
            applyResolution()
        }
    }

    internal val dialogController: SyncConflictDialogController =
        SyncConflictDialogController(
            state = state,
            onFileChoiceChanged = ::setFileChoice,
            onAllChoicesChanged = ::setAllChoices,
            onReviewItemChoiceChanged = ::setReviewItemChoice,
            onAllReviewItemChoicesChanged = ::setAllReviewItemChoices,
            onAcceptSuggestions = ::acceptSuggestedChoices,
            onAutoResolveSafeConflicts = this::autoResolveSafeConflicts,
            onToggleExpanded = ::toggleExpandedFile,
            onApply = ::applyResolution,
            onDismiss = ::dismiss,
            onShowConflictDialog = ::showConflictDialog,
            onShowReviewDialog = ::showReviewDialog,
            onShowRemoteSession = ::showRemoteConflictSession,
        )
}

/** Safe auto-resolve entry; lives outside the ViewModel class for TooManyFunctions budget. */
fun SyncConflictViewModel.autoResolveSafeConflicts() {
    batchApplySafeAutoResolve()
}

internal suspend fun resolveRemoteConflictDialogState(
    current: SyncConflictDialogState.Showing,
    session: RemoteSyncConflictDialogUseCase.OpenSession,
    useCase: RemoteSyncConflictDialogUseCase,
    onSessionUpdated: (RemoteSyncConflictDialogUseCase.OpenSession?) -> Unit,
): SyncConflictDialogState = when (
    val result =
        useCase.resolve(
            session = session,
            resolution = SyncConflictResolution(current.perFileChoices),
        )
) {
    RemoteSyncConflictDialogUseCase.DialogResolveResult.Resolved -> {
        onSessionUpdated(null)
        SyncConflictDialogState.Hidden
    }

    is RemoteSyncConflictDialogUseCase.DialogResolveResult.Pending -> {
        onSessionUpdated(result.session)
        pendingConflictState(current, result.session.conflictSet)
    }
}
