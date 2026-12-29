package com.lomo.app.feature.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.feature.memo.MemoEditorCapabilities
import com.lomo.app.feature.memo.MemoEditorCommandHandler
import com.lomo.app.feature.memo.MemoEditorHostBindings
import com.lomo.app.feature.memo.MemoEditorOperations
import com.lomo.app.feature.memo.MemoEditorSessionState
import com.lomo.app.feature.memo.MemoEditorSurface
import com.lomo.app.feature.memo.MemoEditorToolbarActionIds
import com.lomo.app.feature.memo.memoEditorToolbarTools
import com.lomo.app.feature.memo.unsupportedMemoEditorCommand
import com.lomo.app.provider.MediaLocations
import com.lomo.ui.component.input.InputEditorCommand
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.flow.flowOf

@Composable
internal fun rememberMainMemoEditorSurface(
    editorBindings: MemoEditorHostBindings,
    recordingBindings: MainRecordingBindings,
    onUpdateInputToolbarToolOrder: (List<String>) -> Unit,
    interactionCallbacks: MainScreenInteractionCallbacks,
    imageDirectory: String?,
    rootDirectory: String?,
    imageMap: MediaLocations,
    availableTags: ImmutableList<String>,
    inputHints: ImmutableList<String>,
    quickSaveOnBackEnabled: Boolean,
    inputToolbarToolOrder: ImmutableList<String>,
    isRecording: Boolean,
    onImageDirectoryMissing: () -> Unit,
): MemoEditorSurface {
    val draftId by editorBindings.draftId.collectAsStateWithLifecycle()
    val recordingDuration by remember(isRecording, recordingBindings) {
        if (isRecording) recordingBindings.flows.recordingDuration else flowOf(0L)
    }.collectAsStateWithLifecycle(initialValue = 0L)
    val recordingAmplitude by remember(isRecording, recordingBindings) {
        if (isRecording) recordingBindings.flows.recordingAmplitude else flowOf<Int?>(null)
    }.collectAsStateWithLifecycle(initialValue = null)
    val commands = remember(interactionCallbacks, recordingBindings.actions.onCancelRecording) {
        mainMemoEditorCommands(
            onCancelRecording = recordingBindings.actions.onCancelRecording,
            interactionCallbacks = interactionCallbacks,
        )
    }
    val operations = remember(
        editorBindings.actions.onSaveImages,
        editorBindings.submissions,
        editorBindings.actions.onDiscardInputs,
        interactionCallbacks,
        onUpdateInputToolbarToolOrder,
    ) {
        MemoEditorOperations(
            onSaveImages = editorBindings.actions.onSaveImages,
            onSubmit = { submissionId, session, content, timestampMillis ->
                if (session != null) {
                    editorBindings.submissions.update(submissionId, session, content)
                    editorBindings.submissions.await(submissionId)
                } else {
                    val accepted =
                        interactionCallbacks.onCreateMemo(
                            submissionId,
                            content,
                            timestampMillis,
                        )
                    if (!accepted) {
                        editorBindings.submissions.reject(
                            submissionId,
                            IllegalStateException("Another memo creation is already pending"),
                        )
                        false
                    } else {
                        editorBindings.submissions.await(submissionId)
                    }
                }
            },
            submissionState = editorBindings.submissions.state,
            onDismiss = editorBindings.actions.onDiscardInputs,
            onToolbarOrderChanged = { tools ->
                onUpdateInputToolbarToolOrder(tools.map { tool -> tool.persistedId })
            },
        )
    }
    val capabilities = remember(quickSaveOnBackEnabled, inputToolbarToolOrder) {
        MemoEditorCapabilities(
            quickSaveOnBackEnabled = quickSaveOnBackEnabled,
            toolbarActions = memoEditorToolbarTools(recording = true),
            toolbarToolOrder = inputToolbarToolOrder,
        )
    }
    val session = remember(
        imageDirectory,
        draftId,
        rootDirectory,
        imageMap,
        availableTags,
        inputHints,
        isRecording,
        recordingDuration,
        recordingAmplitude,
        onImageDirectoryMissing,
        interactionCallbacks,
    ) {
        MemoEditorSessionState(
            imageDirectory = imageDirectory,
            ownerDraftId = draftId,
            rootPath = rootDirectory,
            imageMap = imageMap,
            availableTags = availableTags,
            hints = inputHints,
            isRecording = isRecording,
            recordingDuration = recordingDuration,
            recordingAmplitude = recordingAmplitude,
            onImageDirectoryMissing = onImageDirectoryMissing,
            onCameraCaptureError = interactionCallbacks.onCameraCaptureError,
        )
    }
    return remember(session, capabilities, commands, operations) {
        MemoEditorSurface(
            session = session,
            capabilities = capabilities,
            commands = commands,
            operations = operations,
        )
    }
}

private fun mainMemoEditorCommands(
    onCancelRecording: () -> Unit,
    interactionCallbacks: MainScreenInteractionCallbacks,
): MemoEditorCommandHandler = MemoEditorCommandHandler { command ->
    when (command) {
        InputEditorCommand.StopRecording -> interactionCallbacks.onStopRecording()

        InputEditorCommand.CancelRecording -> onCancelRecording()

        is InputEditorCommand.Action ->
            when (command.id) {
                MemoEditorToolbarActionIds.record -> interactionCallbacks.onStartRecording()
                else -> unsupportedMemoEditorCommand(command)
            }

        else -> unsupportedMemoEditorCommand(command)
    }
}
