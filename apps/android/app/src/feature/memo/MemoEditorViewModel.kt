package com.lomo.app.feature.memo

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.feature.common.MemoImageImporter
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.reportUserFailure
import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EngineDiagnosticEvent
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.RecoverableDraftFailure
import com.lomo.domain.usecase.CreateMemoUseCase
import com.lomo.domain.usecase.DraftMediaUseCase
import com.lomo.domain.usecase.EditMemoUseCase
import com.lomo.domain.usecase.MemoCreateDraftUseCase
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

data class MemoEditorScreenState(val draftId: DraftId, val draftText: String = "", val errorMessage: String? = null)

class MemoEditorViewModel(
    createMemoUseCase: CreateMemoUseCase,
    edits: EditMemoUseCase,
    private val imageImporter: MemoImageImporter,
    private val drafts: MemoCreateDraftUseCase,
    private val media: DraftMediaUseCase,
    private val diagnostics: EngineDiagnosticsRecorder,
) : ViewModel() {
    private val screen = MutableStateFlow(MemoEditorScreenState(DraftId.mint()))
    val state: StateFlow<MemoEditorScreenState> = screen.asStateFlow()

    // A local edit supersedes this read, just as it supersedes an older autosave.
    private var draftJob: Job = viewModelScope.launch {
        val saved = drafts.read() ?: return@launch
        ensureActive()
        screen.update { it.copy(draftId = saved.draftId, draftText = saved.content) }
        try {
            media.reconcile(saved.draftId)
        } catch (recoverable: RecoverableDraftFailure) {
            report("editor.restore", recoverable)
        }
    }

    internal val submissions = MemoEditorCommitCoordinator(
        draftId = { state.value.draftId },
        scope = viewModelScope,
        createMemo = createMemoUseCase::invoke,
        updateMemo = edits::update,
        onCreateCommitted = {
            // Do not acknowledge a save while reopening would still recover the submitted draft.
            saveDraft("")
            draftJob.join()
        },
        onStarted = ::clearError,
        onFailure = { report("editor.submit", it) },
    )

    init {
        observeStalledSubmissions()
    }

    /**
     * Publishes the one symptom that throws nothing: a submission that never reaches a terminal
     * state keeps the editor open forever, so the elapsed budget itself has to become observable.
     */
    private fun observeStalledSubmissions() {
        viewModelScope.launch {
            submissions.state.collectLatest { state ->
                if (state is MemoEditorSubmissionState.Submitting) {
                    delay(SUBMISSION_STALL_THRESHOLD_MILLIS)
                    diagnostics.record(
                        EngineDiagnosticEvent.Stalled(
                            label = "editor.submit",
                            durationMillis = SUBMISSION_STALL_THRESHOLD_MILLIS,
                        ),
                    )
                }
            }
        }
    }

    fun saveDraft(text: String) {
        draftJob.cancel()
        val draft = screen.updateAndGet { it.copy(draftText = text) }
        draftJob = viewModelScope.launch {
            runSuspendCatching { drafts.save(draft.draftId, text) }
                .onFailure { report("editor.draft", it) }
        }
    }

    /**
     * Stages multiple images under the lease of [draftId] in order — the effective draft the caller resolved
     * (an open edit session's durable draft, else this editor's own create draft).
     */
    fun saveImages(
        uris: List<android.net.Uri>,
        draftId: DraftId,
        onResult: (List<String>) -> Unit,
        onError: (() -> Unit)? = null,
    ) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            imageImporter.importImages(uris, draftId, onResult) { throwable ->
                report("editor.save_image", throwable, "Failed to save image")
                onError?.invoke()
            }
        }
    }

    fun discardInputs(draftId: DraftId) {
        viewModelScope.launch {
            runSuspendCatching { media.discard(draftId) }
                .onFailure { report("editor.discard", it, "Failed to discard input") }
        }
    }

    private fun report(operation: String, error: Throwable, prefix: String? = null) {
        val message = diagnostics.reportUserFailure(operation, error, prefix)
        screen.update { it.copy(errorMessage = message) }
    }

    fun clearError() {
        screen.update { it.copy(errorMessage = null) }
    }

    internal val hostBindings: MemoEditorHostBindings =
        MemoEditorHostBindings(
            state = state,
            draftId =
            state
                .map { it.draftId }
                .distinctUntilChanged()
                .stateIn(viewModelScope, appWhileSubscribed(), state.value.draftId),
            submissions = submissions,
            actions =
            MemoEditorHostActions(
                onSaveImages = ::saveImages,
                onDiscardInputs = ::discardInputs,
                onReportError = { report("editor.open", it, "Failed to open memo") },
                onClearError = ::clearError,
            ),
        )

    companion object {
        /** A submission still in flight past this budget is reported as stalled. */
        private const val SUBMISSION_STALL_THRESHOLD_MILLIS = 8_000L
    }
}
