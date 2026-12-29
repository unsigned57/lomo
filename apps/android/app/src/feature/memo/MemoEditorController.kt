package com.lomo.app.feature.memo

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoEditSession
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.domain.repository.MemoEditDraftRepository
import com.lomo.domain.repository.MemoReferenceRepository
import com.lomo.ui.component.input.InputEditorActionBadge
import com.lomo.ui.component.input.InputEditorCapabilities
import com.lomo.ui.component.input.InputEditorCommand
import com.lomo.ui.component.input.InputEditorCommandHandler
import com.lomo.ui.component.input.InputEditorDisplayMode
import com.lomo.ui.component.input.InputEditorRecordingState
import com.lomo.ui.component.input.InputEditorSurfaceState
import com.lomo.ui.component.input.InputSheetCallbacks
import com.lomo.ui.component.input.InputSheetState
import com.lomo.ui.icon.LomoIcons
import kotlinx.collections.immutable.toImmutableList
import org.koin.compose.koinInject

enum class MemoEditorMode {
    Compact,
    Expanded,
}

internal const val MEMO_EDITOR_PREVIEW_DEBOUNCE_MILLIS = 250L

internal fun shouldRenderMemoEditorPreview(mode: InputEditorDisplayMode): Boolean =
    mode == InputEditorDisplayMode.Preview

@OptIn(ExperimentalFoundationApi::class)
@Stable
class MemoEditorController
internal constructor() {
    val inputState = TextFieldState()
    internal val submission = MemoEditorSubmissionGate(onCommitted = ::resetSession)

    var isVisible by mutableStateOf(false)
        private set

    var focusRequestToken by mutableLongStateOf(0L)
        private set

    var editingSession: MemoEditSession? by mutableStateOf(null)
        private set

    /** The verified full snapshot of the memo being edited, if a session is open. */
    val editingMemo: Memo?
        get() = editingSession?.run { snapshot.memo }

    val inputValue: TextFieldValue
        get() = TextFieldValue(inputState.text.toString(), inputState.selection, inputState.composition)

    var mode by mutableStateOf(MemoEditorMode.Compact)
        private set

    var displayMode by mutableStateOf(InputEditorDisplayMode.Edit)
        private set

    internal val backfillSelection = MemoBackfillSelectionState()

    var pendingQuote: PendingMemoQuote? by mutableStateOf(null)
        internal set

    internal val canUndo by derivedStateOf { inputState.undoState.canUndo }
    internal val canRedo by derivedStateOf { inputState.undoState.canRedo }

    fun openForCreate(initialText: String = "") = open(null, initialText)

    internal fun openForEdit(session: MemoEditSession) = open(session, session.initialContent)

    private fun open(session: MemoEditSession?, content: String) {
        submission.reset()
        editingSession = session
        updateInputValue(TextFieldValue(content, TextRange(content.length)))
        inputState.undoState.clearHistory()
        mode = MemoEditorMode.Compact
        displayMode = InputEditorDisplayMode.Edit
        backfillSelection.clear()
        pendingQuote = null
        isVisible = true
        focusRequestToken += 1L
    }

    /** Commands supply a complete edit. Keyboard list continuation belongs to the input transformation. */
    internal fun updateInputValue(value: TextFieldValue) {
        inputState.edit {
            replace(0, length, value.text)
            selection = value.selection
        }
    }

    fun undo() {
        inputState.undoState.undo()
    }

    fun redo() {
        inputState.undoState.redo()
    }

    fun ensureVisible() {
        isVisible = true
        focusRequestToken += 1L
    }

    fun setExpanded(expanded: Boolean) {
        if (expanded) {
            if (mode == MemoEditorMode.Expanded) return
            mode = MemoEditorMode.Expanded
        } else {
            if (mode == MemoEditorMode.Compact) return
            mode = MemoEditorMode.Compact
            displayMode = InputEditorDisplayMode.Edit
        }
    }

    fun updateDisplayMode(mode: InputEditorDisplayMode) {
        if (displayMode == mode) return
        val previousDisplayMode = displayMode
        displayMode = mode
        val isRestoringEditFromPreview =
            isVisible &&
                previousDisplayMode == InputEditorDisplayMode.Preview &&
                mode == InputEditorDisplayMode.Edit
        if (isRestoringEditFromPreview) {
            focusRequestToken += 1L
        }
    }

    fun close(): Boolean {
        if (!submission.canDismiss) return false
        resetSession()
        return true
    }

    private fun resetSession() {
        isVisible = false
        editingSession = null
        updateInputValue(TextFieldValue(""))
        inputState.undoState.clearHistory()
        mode = MemoEditorMode.Compact
        displayMode = InputEditorDisplayMode.Edit
        backfillSelection.clear()
        pendingQuote = null
        submission.reset()
    }
}

internal fun MemoEditorController.cancelBackfillSelection() {
    backfillSelection.clear()
}

private fun MemoEditorController.removeText(command: InputEditorCommand.RemoveText) {
    if (inputValue.text != command.sourceText) return
    updateInputValue(
        com.lomo.ui.component.input.removeInputTextRange(inputValue, command.sourceText, command.range),
    )
}

@Composable
fun rememberMemoEditorController(): MemoEditorController = remember { MemoEditorController() }

@Composable
fun MemoEditorSheetHost(
    controller: MemoEditorController,
    surface: MemoEditorSurface,
    onAutoSaveCommitted: () -> Unit = {},
) {
    val memoEditDraftRepository = koinInject<MemoEditDraftRepository>()
    // Keep the persistence effect in the composition even while the sheet is hidden. This lets a
    // terminal close publish `isVisible = false` and synchronously clear the durable edit slot.
    MemoEditorDraftAutosaveEffect(
        controller = controller,
        repository = memoEditDraftRepository,
    )
    if (!controller.isVisible) return

    val session = surface.session
    val markdownWorkspaceRepository = koinInject<MarkdownWorkspaceRepository>()
    val memoReferenceRepository = koinInject<MemoReferenceRepository>()
    val context = LocalContext.current
    var showReferenceSearch by remember { mutableStateOf(false) }
    var showBackfillDialog by remember { mutableStateOf(false) }
    var showReminderDialog by remember { mutableStateOf(false) }
    val insertCoordinates = rememberMemoCoordinateInsertAction(controller)
    val onReminderRequested = rememberReminderInsertGate(onReady = { showReminderDialog = true })
    val mediaActions =
        rememberMemoEditorMediaActions(
            controller = controller,
            session = session,
            onSaveImages = surface.operations.onSaveImages,
        )
    val contentState =
        rememberMemoEditorContentState(
            controller = controller,
            repository = markdownWorkspaceRepository,
            session = session,
        )
    val inputTransformation = remember(contentState) {
        memoEditorInputTransformation { contentState.value }
    }
    val sheetState =
        rememberMemoEditorSheetState(
            controller = controller,
            surface = surface,
            contentState = contentState,
            inputTransformation = inputTransformation,
        )
    val editorCommandHandler =
        rememberMemoEditorCommandHandler(
            controller = controller,
            surface = surface,
            mediaActions = mediaActions,
            insertCoordinates = insertCoordinates,
            onReminderRequested = onReminderRequested,
            onShowBackfillDialog = { showBackfillDialog = true },
            onToggleReferenceSearch = { showReferenceSearch = !showReferenceSearch },
        )
    val sheetCallbacks =
        buildMemoEditorSheetCallbacks(
            controller = controller,
            surface = surface,
            editorCommandHandler = editorCommandHandler,
            memoReferenceRepository = memoReferenceRepository,
            onQuoteFormatFailed = {
                Toast.makeText(context, R.string.reference_failed, Toast.LENGTH_SHORT).show()
            },
            onAutoSaveCommitted = onAutoSaveCommitted,
        )

    LaunchedEffect(controller, surface.operations.submissionState) {
        surface.operations.submissionState.collect { state ->
            controller.submission.onOwnerState(state)
        }
    }

    com.lomo.ui.component.input.InputSheet(
        state = sheetState,
        callbacks = sheetCallbacks,
        slots = com.lomo.ui.component.input.InputSheetSlots(
            topAttachment = {
                PendingMemoQuoteBanner(
                    quote = controller.pendingQuote,
                    onClear = controller::clearPendingQuote,
                )
            },
            picker = rememberMemoReferencePicker(
                controller = controller,
                state = contentState,
                manual = showReferenceSearch,
                onClose = { showReferenceSearch = false },
            ),
        ),
        benchmarkRootTag = BenchmarkAnchorContract.INPUT_SHEET_ROOT,
        benchmarkEditorTag = BenchmarkAnchorContract.INPUT_EDITOR,
        benchmarkSubmitTag = BenchmarkAnchorContract.INPUT_SUBMIT,
        benchmarkExpandTag = BenchmarkAnchorContract.INPUT_EDITOR_EXPAND,
    )

    MemoEditorAuxDialogs(
        controller = controller,
        showBackfillDialog = showBackfillDialog,
        showReminderDialog = showReminderDialog,
        onDismissBackfill = { showBackfillDialog = false },
        onDismissReminder = { showReminderDialog = false },
    )
}

private fun rememberMemoEditorCommandHandler(
    controller: MemoEditorController,
    surface: MemoEditorSurface,
    mediaActions: MemoEditorMediaActions,
    insertCoordinates: () -> Unit,
    onReminderRequested: () -> Unit,
    onShowBackfillDialog: () -> Unit,
    onToggleReferenceSearch: () -> Unit,
): InputEditorCommandHandler = InputEditorCommandHandler { command ->
    when (command) {
        InputEditorCommand.Undo -> controller.undo()

        InputEditorCommand.Redo -> controller.redo()

        is InputEditorCommand.RemoveText -> controller.removeText(command)

        is InputEditorCommand.Action ->
            when (command.id) {
                MemoEditorToolbarActionIds.camera -> mediaActions.onCameraClick()

                MemoEditorToolbarActionIds.video -> mediaActions.onVideoClick()

                MemoEditorToolbarActionIds.image -> mediaActions.onImageClick()

                MemoEditorToolbarActionIds.backfill -> {
                    if (shouldOpenMemoBackfillDialog(isEditingExistingMemo = controller.editingMemo != null)) {
                        onShowBackfillDialog()
                    }
                }

                MemoEditorToolbarActionIds.clearBackfill -> controller.cancelBackfillSelection()

                MemoEditorToolbarActionIds.reference -> onToggleReferenceSearch()

                MemoEditorToolbarActionIds.reminder -> onReminderRequested()

                MemoEditorToolbarActionIds.location -> insertCoordinates()

                else -> surface.commands.dispatch(command)
            }

        else -> surface.commands.dispatch(command)
    }
}

@Composable
private fun MemoEditorAuxDialogs(
    controller: MemoEditorController,
    showBackfillDialog: Boolean,
    showReminderDialog: Boolean,
    onDismissBackfill: () -> Unit,
    onDismissReminder: () -> Unit,
) {
    if (showBackfillDialog) {
        MemoBackfillDateTimeDialog(
            initialTimestampMillis = controller.backfillSelection.timestampMillis,
            onDismiss = onDismissBackfill,
            onConfirm = { timestampMillis ->
                controller.backfillSelection.setTimestampForCreate(
                    timestampMillis = timestampMillis,
                    isEditingExistingMemo = controller.editingMemo != null,
                )
                onDismissBackfill()
            },
        )
    }
    if (showReminderDialog) {
        ReminderInsertDialog(
            onDismiss = onDismissReminder,
            onConfirm = { token ->
                controller.updateInputValue(buildReminderInsertionValue(controller.inputValue, token))
                onDismissReminder()
            },
        )
    }
}

@Composable
private fun rememberMemoEditorSheetState(
    controller: MemoEditorController,
    surface: MemoEditorSurface,
    contentState: State<MemoEditorContentState>,
    inputTransformation: androidx.compose.foundation.text.input.InputTransformation,
): InputSheetState {
    val session = surface.session
    // A plain text edit changes the render document. Only the preview and an active
    // reference picker need that document. The rest of the sheet observes annotation changes.
    val annotations by remember(contentState) { derivedStateOf { contentState.value.annotations } }
    val preview = remember(contentState) { derivedStateOf { contentState.value.renderState } }
    val reminders = annotations.reminders
    val annotationSource = if (reminders.isEmpty() && annotations.links.isEmpty()) {
        null
    } else {
        contentState.value.sourceText
    }
    val order = surface.capabilities.toolbarToolOrder
    val available = surface.capabilities.toolbarActions
    val canUndo = controller.canUndo
    val canRedo = controller.canRedo
    val canBackfill = controller.editingMemo == null
    val capabilities = remember(available, canUndo, canRedo, canBackfill) {
        InputEditorCapabilities(memoEditorToolbarToolMetadata(available, canUndo, canRedo, canBackfill))
    }
    return InputSheetState(
        surface = InputEditorSurfaceState(
            inputState = controller.inputState,
            inputTransformation = inputTransformation,
            previewState = preview,
            focusRequestToken = controller.focusRequestToken,
            isExpanded = controller.mode == MemoEditorMode.Expanded,
            displayMode = controller.displayMode,
            availableTags = session.availableTags,
            recordingState =
            InputEditorRecordingState(
                isRecording = session.isRecording,
                durationMillis = session.recordingDuration,
                amplitude = session.recordingAmplitude,
            ),
            hints = session.hints,
            toolbarOrder = remember(order) {
                order.mapNotNull { id ->
                    com.lomo.ui.component.input.InputToolbarActionId.fromPersistedId(id)
                }.toImmutableList()
            },
            capabilities = capabilities,
            links = annotations.links,
            hiddenTextRanges = annotations.hiddenRanges,
            annotationsSourceText = annotationSource,
            canSubmitWhenTextBlank = controller.pendingQuote != null,
            actionBadges = buildList {
                controller.backfillSelection.timestampMillis?.let { timestampMillis ->
                    add(
                        InputEditorActionBadge(
                            text =
                            formatMemoBackfillBadgeText(
                                timestampMillis = timestampMillis,
                            ),
                            icon = LomoIcons.History,
                            command = InputEditorCommand.Action(MemoEditorToolbarActionIds.clearBackfill),
                            benchmarkTag = BenchmarkAnchorContract.INPUT_BACKFILL_BADGE,
                        ),
                    )
                }
                reminders.forEach { reminder ->
                    add(
                        InputEditorActionBadge(
                            text = reminder.label,
                            icon = LomoIcons.Notifications,
                            command = InputEditorCommand.RemoveText(checkNotNull(annotationSource), reminder.range),
                            benchmarkTag = BenchmarkAnchorContract.INPUT_REMINDER_BADGE,
                        ),
                    )
                }
            }.toImmutableList(),
        ),
        ownerSubmission = controller.submission.ownerSubmission,
    )
}

private fun buildMemoEditorSheetCallbacks(
    controller: MemoEditorController,
    surface: MemoEditorSurface,
    editorCommandHandler: InputEditorCommandHandler,
    memoReferenceRepository: MemoReferenceRepository,
    onQuoteFormatFailed: () -> Unit,
    onAutoSaveCommitted: () -> Unit,
): InputSheetCallbacks = InputSheetCallbacks(
    onInputValueChange = controller::updateInputValue,
    onDismiss = {
        // Resolve the lease owner before close() clears the session: an edit session owns
        // its adopted durable draft, a create session owns the surface owner's draft.
        val dismissedDraftId = controller.editingSession?.draftId ?: surface.session.ownerDraftId
        if (controller.close()) {
            surface.operations.onDismiss?.invoke(dismissedDraftId)
        }
    },
    onExpandedChange = controller::setExpanded,
    onDisplayModeChange = controller::updateDisplayMode,
    onSubmit = { content ->
        val submissionId = controller.submission.begin()
        if (submissionId == null) {
            false
        } else {
            val timestampMillis =
                controller.backfillSelection.timestampMillisForCreateSubmit(
                    isEditingExistingMemo = controller.editingMemo != null,
                )
            val resolution =
                resolveSubmittedContentWithPendingQuote(
                    pendingQuote = controller.pendingQuote,
                    body = content,
                    editorId = controller.editingMemo?.id,
                    memoReferenceRepository = memoReferenceRepository,
                )
            when (resolution) {
                QuoteSubmitResolution.FormatFailed -> {
                    controller.submission.fail(submissionId)
                    onQuoteFormatFailed()
                    false
                }

                is QuoteSubmitResolution.Ready -> {
                    val committed =
                        surface.operations.onSubmit(
                            submissionId,
                            controller.editingSession,
                            resolution.content,
                            timestampMillis,
                        )
                    if (committed) {
                        controller.submission.commit(submissionId)
                        true
                    } else {
                        controller.submission.fail(submissionId)
                        false
                    }
                }
            }
        }
    },
    commands = editorCommandHandler,
    onToolbarOrderChanged = surface.operations.onToolbarOrderChanged,
    autoSubmitOnDismiss = surface.capabilities.quickSaveOnBackEnabled && controller.editingMemo == null,
    hasDraftPersistence = controller.editingMemo == null,
    // The sheet fires this only after a submission reports a durable commit; rejected or
    // failed sends restore the editor instead and never surface "saved".
    onAutoSaveCommitted = onAutoSaveCommitted,
)
