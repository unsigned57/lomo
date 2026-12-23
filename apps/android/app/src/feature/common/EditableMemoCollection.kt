package com.lomo.app.feature.common

import android.net.Uri
import com.lomo.app.feature.main.MemoUiMapper
import com.lomo.app.feature.main.memoMedia
import com.lomo.app.feature.memo.MemoEditorAttemptStore
import com.lomo.app.feature.memo.MemoEditorSubmissionId
import com.lomo.app.feature.memo.MemoEditorSubmissionStateMachine
import com.lomo.app.provider.MediaResolver
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoEditSession
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.usecase.EditMemoUseCase
import com.lomo.domain.usecase.ToggleMemoCheckboxUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

data class EditableMemoCollectionDependencies(
    val diagnostics: EngineDiagnosticsRecorder,
    val appConfigStateProvider: AppConfigStateProvider,
    val appConfigUiCoordinator: AppConfigUiCoordinator,
    val imageMapProvider: MediaResolver,
    val memoUiMapper: MemoUiMapper,
    val edits: EditMemoUseCase,
    val imageImporter: MemoImageImporter,
    val toggleMemoCheckboxUseCase: ToggleMemoCheckboxUseCase,
)

/** Search and tag results share editor ownership, image selection and row actions. */
internal class EditableMemoCollection(
    private val dependencies: EditableMemoCollectionDependencies,
    private val scope: CoroutineScope,
) {
    val appPreferences = dependencies.appConfigStateProvider.appPreferences
    val rootDirectory = dependencies.appConfigStateProvider.rootDirectory
    val imageDirectory = dependencies.appConfigStateProvider.imageDirectory
    val imageMap = dependencies.imageMapProvider.imageMap
    val media = memoMedia(rootDirectory, imageDirectory, imageMap)
    val actions = MemoCollectionActions(dependencies.diagnostics, scope) { memo ->
        dependencies.memoUiMapper.mapToUiModel(memo, rootDirectory.value, imageDirectory.value, imageMap.value)
    }
    val ownerDraftId = DraftId.mint()
    private val editorSubmissionStateMachine = MemoEditorSubmissionStateMachine()
    private val editorAttempts = MemoEditorAttemptStore({ ownerDraftId })
    val editorSubmissionState = editorSubmissionStateMachine.state

    fun deleteMemo(memo: Memo, anchoredAfterKey: String?) = actions.removeRow(
        memo,
        anchoredAfterKey,
        "Failed to delete memo",
        mutation = dependencies.edits::delete,
    )

    fun toggleTodo(memo: Memo, actionSpan: MarkdownSourceSpan) {
        actions.launchMutation("Failed to update todo") { dependencies.toggleMemoCheckboxUseCase(memo, actionSpan) }
    }

    fun reportError(throwable: Throwable) = actions.report(throwable, "Failed to open memo")

    val updateInputToolbarToolOrder: (List<String>) -> Unit = { toolIds ->
        scope.launch { dependencies.appConfigUiCoordinator.updateInputToolbarToolOrder(toolIds) }
    }

    suspend fun submitMemoUpdate(
        submissionId: MemoEditorSubmissionId,
        session: MemoEditSession,
        newContent: String,
    ): Boolean {
        editorSubmissionStateMachine.launch(
            scope = scope,
            submissionId = submissionId,
            onFailure = { throwable -> actions.report(throwable, "Failed to update memo") },
        ) { previous ->
            dependencies.edits.update(editorAttempts.update(session, newContent, previous))
        }
        return editorSubmissionStateMachine.await(submissionId)
    }

    /**
     * Stages multiple images under the lease of [draftId] in order — the effective draft the caller resolved
     * (an open edit session's durable draft, else this surface's own).
     */
    fun saveImages(
        uris: List<Uri>,
        draftId: DraftId,
        onResult: (List<String>) -> Unit,
        onError: (() -> Unit)? = null,
    ) {
        if (uris.isEmpty()) return
        scope.launch {
            dependencies.imageImporter.importImages(uris, draftId, onResult) { throwable ->
                actions.report(throwable, "Failed to save image")
                onError?.invoke()
            }
        }
    }
}
