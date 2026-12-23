package com.lomo.app.feature.memo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.lomo.domain.model.Memo
import com.lomo.domain.model.RecoverableDraftFailure
import com.lomo.domain.usecase.DraftMediaUseCase
import com.lomo.domain.usecase.LoadEditableMemoUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun rememberFullMemoEditorOpener(
    controller: MemoEditorController,
    onFailure: (Throwable) -> Unit,
): (String) -> Unit {
    val load = koinInject<LoadEditableMemoUseCase>()
    val drafts = koinInject<DraftMediaUseCase>()
    val scope = rememberCoroutineScope()
    val editor = rememberUpdatedState(controller)
    val report = rememberUpdatedState(onFailure)
    return remember(scope, load, drafts) {
        { memoId: String ->
            scope.launch {
                val session = try {
                    load(memoId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    report.value(failure)
                    return@launch
                }
                try {
                    drafts.reconcile(session.draftId)
                } catch (recoverable: RecoverableDraftFailure) {
                    // A missing attachment must not prevent recovery of the draft text.
                    report.value(recoverable)
                }
                editor.value.openForEdit(session)
            }
        }
    }
}

@Composable
fun MemoInteractionHost(
    menuCommandHandler: MemoMenuCommandHandler,
    editorSurface: MemoEditorSurface,
    onEditorOpenFailure: (Throwable) -> Unit,
    onAutoSaveCommitted: () -> Unit = {},
    controller: MemoEditorController = rememberMemoEditorController(),
    content: @Composable (
        showMenu: (MemoMenuSelection) -> Unit,
        openEditor: (Memo) -> Unit,
    ) -> Unit,
) {
    val openFullMemoEditor = rememberFullMemoEditorOpener(controller, onEditorOpenFailure)
    MemoMenuBinder(commandHandler = menuCommandHandler) { showMenu ->
        content(showMenu) { memo -> openFullMemoEditor(memo.id) }

        MemoEditorSheetHost(
            controller = controller,
            surface = editorSurface,
            onAutoSaveCommitted = onAutoSaveCommitted,
        )
    }
}
