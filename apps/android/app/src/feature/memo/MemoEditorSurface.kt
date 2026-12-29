package com.lomo.app.feature.memo

import android.Manifest
import android.net.Uri
import com.lomo.app.R
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.MemoEditSession
import com.lomo.ui.component.input.InputEditorCommand
import com.lomo.ui.component.input.InputToolbarActionId
import com.lomo.ui.component.input.InputToolbarTool
import com.lomo.ui.component.input.InputToolbarToolPlacement
import com.lomo.ui.component.input.InputToolbarToolTintRole
import com.lomo.ui.icon.LomoIcons
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.flow.StateFlow

data class MemoEditorSessionState(
    val imageDirectory: String?,
    /**
     * Draft identity that owns media staged while no edit session is open — the surface owner's
     * own durable draft. When the controller is editing a memo, the session's draftId wins.
     */
    val ownerDraftId: DraftId,
    val rootPath: String? = null,
    val imageMap: MediaLocations = MediaLocations(),
    val availableTags: ImmutableList<String> = persistentListOf(),
    val hints: ImmutableList<String> = persistentListOf(),
    val isRecording: Boolean = false,
    val recordingDuration: Long = 0L,
    val recordingAmplitude: Int? = null,
    val onImageDirectoryMissing: (() -> Unit)? = null,
    val onCameraCaptureError: ((Throwable) -> Unit)? = null,
)

data class MemoEditorCapabilities(
    val quickSaveOnBackEnabled: Boolean,
    val toolbarActions: ImmutableSet<InputToolbarActionId> =
        memoEditorToolbarTools(recording = false),
    val toolbarToolOrder: ImmutableList<String> = persistentListOf(),
)

fun interface MemoEditorCommandHandler {
    fun dispatch(command: InputEditorCommand)
}

data class MemoEditorOperations(
    /**
     * Stages images under the lease of [draftId] — the effective draft the caller resolved
     * (edit session's durable draft, else the surface owner's). Never invents an owner.
     */
    val onSaveImages: (
        uris: List<Uri>,
        draftId: DraftId,
        onResult: (List<String>) -> Unit,
        onError: (() -> Unit)?,
    ) -> Unit,
    /**
     * Submits the editor buffer. [session] is non-null exactly when the editor is editing an
     * existing memo, and carries the verified full snapshot plus the durable draft identity.
     */
    val onSubmit: suspend (
        submissionId: MemoEditorSubmissionId,
        session: MemoEditSession?,
        content: String,
        timestampMillis: Long?,
    ) -> Boolean,
    /**
     * The owning submission state for this editor host.
     *
     * The editor lock is a projection of this flow, never of a value returned through composition:
     * the owner outlives every composition that observes it, so a torn-down acknowledgement path
     * must still resolve the editor.
     */
    val submissionState: StateFlow<MemoEditorSubmissionState>,
    /** The effective draft whose leases must be released on dismissal. */
    val onDismiss: ((DraftId) -> Unit)?,
    val onToolbarOrderChanged: (List<InputToolbarActionId>) -> Unit,
)

data class MemoEditorSurface(
    val session: MemoEditorSessionState,
    val capabilities: MemoEditorCapabilities,
    val commands: MemoEditorCommandHandler,
    val operations: MemoEditorOperations,
)

object MemoEditorToolbarActionIds {
    val capture = InputToolbarActionId("capture")
    val video = InputToolbarActionId("video")
    val camera = InputToolbarActionId("camera")
    val image = InputToolbarActionId("image")
    val record = InputToolbarActionId("record")
    val tag = InputToolbarActionId("tag")
    val reference = InputToolbarActionId("reference")
    val backfill = InputToolbarActionId("backfill")
    val clearBackfill = InputToolbarActionId("clear-backfill")
    val todo = InputToolbarActionId("todo")
    val reminder = InputToolbarActionId("reminder")
    val location = InputToolbarActionId("location")
    val underline = InputToolbarActionId("underline")
    val undo = InputToolbarActionId("undo")
    val redo = InputToolbarActionId("redo")
}

fun defaultMemoEditorToolbarOrder(): List<InputToolbarActionId> = listOf(
    MemoEditorToolbarActionIds.capture,
    MemoEditorToolbarActionIds.image,
    MemoEditorToolbarActionIds.tag,
    MemoEditorToolbarActionIds.reference,
    MemoEditorToolbarActionIds.backfill,
    MemoEditorToolbarActionIds.todo,
    MemoEditorToolbarActionIds.reminder,
    MemoEditorToolbarActionIds.location,
    MemoEditorToolbarActionIds.underline,
    MemoEditorToolbarActionIds.undo,
    MemoEditorToolbarActionIds.redo,
)

fun memoEditorToolbarToolMetadata(
    availableActions: Set<InputToolbarActionId>,
    canUndo: Boolean,
    canRedo: Boolean,
    canBackfill: Boolean,
): ImmutableList<InputToolbarTool> = defaultMemoEditorToolbarOrder()
    .asSequence()
    .filter { actionId -> actionId in availableActions }
    .mapNotNull { actionId ->
        if (actionId == MemoEditorToolbarActionIds.capture) {
            val subTools = listOf(
                MemoEditorToolbarActionIds.camera,
                MemoEditorToolbarActionIds.record,
                MemoEditorToolbarActionIds.video,
            ).filter { it in availableActions }
                .map { subId ->
                    memoEditorToolbarTool(
                        actionId = subId,
                        canUndo = canUndo,
                        canRedo = canRedo,
                        canBackfill = canBackfill,
                    )
                }.toImmutableList()
            if (subTools.isEmpty()) {
                null
            } else {
                toolbarTool(
                    actionId = actionId,
                    contentDescriptionRes = R.string.cd_memo_editor_capture,
                    icon = LomoIcons.PhotoCamera,
                    subTools = subTools,
                )
            }
        } else {
            memoEditorToolbarTool(
                actionId = actionId,
                canUndo = canUndo,
                canRedo = canRedo,
                canBackfill = canBackfill,
            )
        }
    }.toImmutableList()

fun unsupportedMemoEditorCommand(command: InputEditorCommand): Nothing =
    error("Unsupported memo editor command reached app adapter: $command")

fun existingMemoEditorSurface(
    session: MemoEditorSessionState,
    toolbarToolOrder: ImmutableList<String>,
    onUpdateMemo: suspend (MemoEditorSubmissionId, MemoEditSession, String) -> Boolean,
    submissionState: StateFlow<MemoEditorSubmissionState>,
    onSaveImages: (
        uris: List<Uri>,
        draftId: DraftId,
        onResult: (List<String>) -> Unit,
        onError: (() -> Unit)?,
    ) -> Unit,
    onToolbarOrderChanged: (List<String>) -> Unit,
): MemoEditorSurface = MemoEditorSurface(
    session = session,
    capabilities =
    MemoEditorCapabilities(
        quickSaveOnBackEnabled = false,
        toolbarActions = memoEditorToolbarTools(recording = false),
        toolbarToolOrder = toolbarToolOrder,
    ),
    commands = MemoEditorCommandHandler(::unsupportedMemoEditorCommand),
    operations =
    MemoEditorOperations(
        onSaveImages = onSaveImages,
        onSubmit = { submissionId, editSession, content, _ ->
            checkNotNull(editSession) {
                "Existing memo editor surface cannot submit a new memo"
            }
            onUpdateMemo(submissionId, editSession, content)
        },
        submissionState = submissionState,
        onDismiss = null,
        onToolbarOrderChanged = { tools ->
            onToolbarOrderChanged(tools.map { tool -> tool.persistedId })
        },
    ),
)

fun memoEditorToolbarTools(recording: Boolean): ImmutableSet<InputToolbarActionId> {
    val subTools = buildList {
        add(MemoEditorToolbarActionIds.camera)
        if (recording) add(MemoEditorToolbarActionIds.record)
        add(MemoEditorToolbarActionIds.video)
    }
    return (defaultMemoEditorToolbarOrder() + subTools).toPersistentSet()
}

private fun memoEditorToolbarTool(
    actionId: InputToolbarActionId,
    canUndo: Boolean,
    canRedo: Boolean,
    canBackfill: Boolean,
): InputToolbarTool = when (actionId) {
    MemoEditorToolbarActionIds.camera ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.cd_memo_editor_take_photo,
            icon = LomoIcons.PhotoCamera,
        )

    MemoEditorToolbarActionIds.video ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.memo_record_video,
            icon = LomoIcons.Videocam,
        )

    MemoEditorToolbarActionIds.image ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.cd_memo_editor_add_image,
            icon = LomoIcons.Image,
        )

    MemoEditorToolbarActionIds.record ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.cd_memo_editor_add_voice_memo,
            icon = LomoIcons.Mic,
            requiredPermission = Manifest.permission.RECORD_AUDIO,
        )

    MemoEditorToolbarActionIds.tag ->
        InputToolbarTool(
            id = actionId,
            icon = LomoIcons.Label,
            contentDescriptionRes = R.string.cd_memo_editor_add_tag,
            command = InputEditorCommand.ToggleTagSelector,
            enabled = true,
        )

    MemoEditorToolbarActionIds.reference ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.reference_search,
            icon = LomoIcons.AlternateEmail,
        )

    MemoEditorToolbarActionIds.backfill ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.cd_memo_editor_backfill_memo,
            icon = LomoIcons.History,
            enabled = canBackfill,
            placement = InputToolbarToolPlacement.SecondaryTray,
        )

    MemoEditorToolbarActionIds.todo ->
        InputToolbarTool(
            id = actionId,
            icon = LomoIcons.CheckBox,
            contentDescriptionRes = R.string.cd_memo_editor_add_checkbox,
            command = InputEditorCommand.InsertTodo,
            enabled = true,
        )

    MemoEditorToolbarActionIds.reminder ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.cd_memo_editor_add_reminder,
            icon = LomoIcons.Notifications,
            placement = InputToolbarToolPlacement.SecondaryTray,
        )

    MemoEditorToolbarActionIds.location ->
        toolbarTool(
            actionId = actionId,
            contentDescriptionRes = R.string.memo_coordinates_title,
            icon = LomoIcons.LocationOn,
            placement = InputToolbarToolPlacement.SecondaryTray,
        )

    MemoEditorToolbarActionIds.underline ->
        InputToolbarTool(
            id = actionId,
            icon = LomoIcons.FormatUnderlined,
            contentDescriptionRes = R.string.cd_memo_editor_add_underline,
            command = InputEditorCommand.InsertUnderline,
            enabled = true,
            placement = InputToolbarToolPlacement.SecondaryTray,
        )

    MemoEditorToolbarActionIds.undo ->
        InputToolbarTool(
            id = actionId,
            icon = LomoIcons.Undo,
            contentDescriptionRes = R.string.cd_memo_editor_undo,
            command = InputEditorCommand.Undo,
            enabled = canUndo,
            placement = InputToolbarToolPlacement.HeaderEnd,
        )

    MemoEditorToolbarActionIds.redo ->
        InputToolbarTool(
            id = actionId,
            icon = LomoIcons.Redo,
            contentDescriptionRes = R.string.cd_memo_editor_redo,
            command = InputEditorCommand.Redo,
            enabled = canRedo,
            placement = InputToolbarToolPlacement.HeaderEnd,
        )

    else -> error("Unsupported memo toolbar action id: ${actionId.persistedId}")
}

private fun toolbarTool(
    actionId: InputToolbarActionId,
    contentDescriptionRes: Int,
    icon: com.lomo.ui.icon.LomoIcons,
    enabled: Boolean = true,
    tintRole: InputToolbarToolTintRole = InputToolbarToolTintRole.Default,
    placement: InputToolbarToolPlacement = InputToolbarToolPlacement.Primary,
    requiredPermission: String? = null,
    subTools: ImmutableList<InputToolbarTool> = persistentListOf(),
): InputToolbarTool = InputToolbarTool(
    id = actionId,
    icon = icon,
    contentDescriptionRes = contentDescriptionRes,
    command = InputEditorCommand.Action(actionId),
    enabled = enabled,
    tintRole = tintRole,
    placement = placement,
    requiredPermission = requiredPermission,
    subTools = subTools,
)
