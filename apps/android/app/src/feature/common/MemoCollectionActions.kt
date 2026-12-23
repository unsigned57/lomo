package com.lomo.app.feature.common

import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoOperationId
import com.lomo.ui.component.common.ExitAnimationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Owns the lifetime of one row exit, including cancellation and rollback. */
internal class MemoCollectionActions(
    private val diagnostics: EngineDiagnosticsRecorder,
    private val scope: CoroutineScope,
    private val mapToUiModel: suspend (Memo) -> MemoUiModel,
) {
    val exitAnimationRegistry = ExitAnimationRegistry<MemoUiModel>()
    val deletingMemoIds = exitAnimationRegistry.entries.map { it.keys }
        .stateIn(scope, appWhileSubscribed(), emptySet())
    private val pending = mutableSetOf<String>()
    private val error = MutableStateFlow<String?>(null)
    val errorMessage = error.asStateFlow()

    fun clearError() {
        error.value = null
    }

    fun report(throwable: Throwable, fallbackMessage: String) {
        if (throwable is CancellationException) throw throwable
        timber.log.Timber.w(throwable, "Memo collection action failed: %s", fallbackMessage)
        error.value = diagnostics.reportUserFailure("memo.collection", throwable, fallbackMessage)
    }

    fun launchMutation(fallbackMessage: String, mutation: suspend () -> Unit) {
        scope.launch {
            runSuspendCatching { mutation() }.onFailure { report(it, fallbackMessage) }
        }
    }

    fun removeRow(
        memo: Memo,
        anchoredAfterKey: String?,
        fallbackMessage: String,
        onCommitted: (Memo) -> Unit = {},
        mutation: suspend (Memo, MemoOperationId) -> Unit,
    ) {
        if (memo.id in exitAnimationRegistry.entries.value || !pending.add(memo.id)) return
        val operationId = newMemoOperationId()
        launchMutation(fallbackMessage) {
            try {
                runDeleteAnimationWithRollback(
                    itemId = memo.id,
                    registry = exitAnimationRegistry,
                    item = mapToUiModel(memo),
                    anchoredAfterKey = anchoredAfterKey,
                    mutation = { mutation(memo, operationId) },
                )
                onCommitted(memo)
            } finally {
                pending.remove(memo.id)
            }
        }
    }
}
