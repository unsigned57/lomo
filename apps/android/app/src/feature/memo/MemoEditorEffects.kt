package com.lomo.app.feature.memo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import com.lomo.domain.model.MemoEditDraft
import com.lomo.domain.model.MemoEditSession
import com.lomo.domain.model.markdown.MarkdownRenderContractException
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.domain.repository.MemoEditDraftRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.ui.component.markdown.MarkdownRenderState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private const val MEMO_EDITOR_DRAFT_DEBOUNCE_MILLIS = 500L
private const val MEMO_EDITOR_EDIT_DEBOUNCE_MILLIS = 150L

@Composable
internal fun MemoEditorDraftAutosaveEffect(controller: MemoEditorController, repository: MemoEditDraftRepository) {
    LaunchedEffect(controller, repository) {
        var lastPersistedMemoId: String? = null
        snapshotFlow {
            // A new memo has its own draft slot. Only observe text while editing an existing memo.
            val session = controller.editingSession
            if (session != null && controller.isVisible) {
                MemoEditDraftAutosaveState(session, controller.inputState.text.toString())
            } else {
                null
            }
        }.collectLatest { state ->
            val memoId = state?.run { session.snapshot.memo.id }
            if (lastPersistedMemoId != null && lastPersistedMemoId != memoId) {
                repository.clear(checkNotNull(lastPersistedMemoId))
                lastPersistedMemoId = null
            }
            val session = state?.session ?: return@collectLatest
            val baseline = session.snapshot.baseline
            delay(MEMO_EDITOR_DRAFT_DEBOUNCE_MILLIS)
            repository.write(
                MemoEditDraft(
                    draftId = session.draftId,
                    memoId = baseline.memoId,
                    baselineRevision = baseline.contentRevision,
                    baselineFingerprint = baseline.fileFingerprint,
                    content = state.text,
                ),
            )
            lastPersistedMemoId = baseline.memoId
        }
    }
}

@Composable
internal fun rememberMemoEditorContentState(
    controller: MemoEditorController,
    repository: MarkdownWorkspaceRepository,
    session: MemoEditorSessionState,
): State<MemoEditorContentState> {
    val imageContentResolver = remember { com.lomo.app.feature.main.MemoUiImageContentResolver() }
    val dispatcherProvider = org.koin.compose.koinInject<DispatcherProvider>()
    val tokenFactory = org.koin.compose.koinInject<com.lomo.domain.repository.ReminderTokenFactory>()
    val contentState = remember(controller, repository) {
        mutableStateOf(MemoEditorContentState("", MarkdownRenderState.Pending))
    }
    val previewRequested = shouldRenderMemoEditorPreview(controller.displayMode)
    val rootPath = session.rootPath
    val imageDirectory = session.imageDirectory
    val imageMap = session.imageMap
    LaunchedEffect(controller, previewRequested, repository, rootPath, imageDirectory, imageMap, tokenFactory) {
        var hasRenderedOnce = false
        snapshotFlow { controller.inputState.text.toString() }
            .collectLatest { sourceText ->
                if (hasRenderedOnce) {
                    delay(
                        if (previewRequested) {
                            MEMO_EDITOR_PREVIEW_DEBOUNCE_MILLIS
                        } else {
                            MEMO_EDITOR_EDIT_DEBOUNCE_MILLIS
                        },
                    )
                }
                hasRenderedOnce = true
                val dispatcher = if (previewRequested) dispatcherProvider.io else dispatcherProvider.default
                contentState.value = withContext(dispatcher) {
                    try {
                        val document = repository.renderMarkdown(sourceText)
                        val annotations = projectMemoEditorAnnotations(
                            sourceText,
                            document,
                            tokenFactory::dueAt,
                        )
                        val previewDocument = if (previewRequested) {
                            imageContentResolver.resolveRenderDocumentImages(
                                document,
                                rootPath,
                                imageDirectory,
                                imageMap,
                            )
                        } else {
                            document
                        }
                        MemoEditorContentState(sourceText, MarkdownRenderState.Ready(previewDocument), annotations)
                    } catch (failure: MarkdownRenderContractException) {
                        MemoEditorContentState(sourceText, MarkdownRenderState.Failed(failure.code))
                    } catch (failure: IllegalStateException) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        MemoEditorContentState(sourceText, MarkdownRenderState.Failed("workspace_not_ready"))
                    }
                }
            }
    }
    return contentState
}

private data class MemoEditDraftAutosaveState(val session: MemoEditSession, val text: String)
