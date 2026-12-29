package com.lomo.app.feature.memo

import android.net.Uri
import androidx.compose.runtime.Stable
import com.lomo.domain.model.DraftId
import kotlinx.coroutines.flow.StateFlow

/** Non-ViewModel media, draft, and error callbacks exposed by [MemoEditorViewModel] to UI hosts. */
@Stable
internal data class MemoEditorHostActions(
    val onSaveImages: (List<Uri>, DraftId, (List<String>) -> Unit, (() -> Unit)?) -> Unit,
    val onDiscardInputs: (DraftId) -> Unit,
    val onReportError: (Throwable) -> Unit,
    val onClearError: () -> Unit,
)

/** Cohesive host binding surface for [MemoEditorViewModel] without forwarding the ViewModel itself. */
@Stable
internal data class MemoEditorHostBindings(
    val state: StateFlow<MemoEditorScreenState>,
    val draftId: StateFlow<DraftId>,
    val submissions: MemoEditorCommitCoordinator,
    val actions: MemoEditorHostActions,
)
