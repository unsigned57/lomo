package com.lomo.app.feature.share

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.recordApplicationFailure
import com.lomo.app.feature.common.toUserMessage
import com.lomo.app.navigation.ShareRoutePayloadStore
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.ShareTransferState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ShareViewModel(
    private val diagnostics: EngineDiagnosticsRecorder,
    val lan: LanShareUiCoordinator,
    savedStateHandle: SavedStateHandle,
    shares: ShareRoutePayloadStore,
) : ViewModel() {
    private val timestamp = savedStateHandle.get<Long>("memoTimestamp") ?: 0L
    private val error = MutableStateFlow<ShareFeedback?>(null)
    private val payload = viewModelScope.async {
        val key = savedStateHandle.get<String>("payloadKey").orEmpty()
        val memo = shares.consumeMemoContent(key).orEmpty().ifBlank {
            savedStateHandle.get<String>("memoContent").orEmpty()
        }
        if (memo.isBlank()) error.value = ShareFeedback(ShareProblem.ContentUnavailable)
        memo
    }

    val uiState: StateFlow<ShareScreenUiState> = combine(
        flow { emit(payload.await()) },
        lan.discovery(viewModelScope),
        lan.transferState,
        lan.deviceName,
        error,
    ) { memo, discovery, transfer, name, problem ->
        ShareScreenUiState(memo, discovery, transfer, name, problem)
    }.stateIn(
        viewModelScope,
        appWhileSubscribed(),
        ShareScreenUiState(memoContent = ""),
    )

    fun sendMemo(device: DiscoveredDevice) {
        perform(ShareProblem.Send) {
            val memo = payload.await()
            when {
                memo.isBlank() -> error.value = ShareFeedback(ShareProblem.ContentUnavailable)
                !lan.enabled() -> error.value = ShareFeedback(ShareProblem.Disabled)
                else -> lan.send(device, memo, timestamp)
            }
        }
    }

    fun clearOperationError() {
        error.value = null
    }

    fun updateLanShareDeviceName(deviceName: String) {
        perform(ShareProblem.Rename) { lan.rename(deviceName) }
    }

    fun resetTransferState() {
        perform(ShareProblem.Reset) { lan.resetTransfer() }
    }

    private fun perform(problem: ShareProblem, action: suspend () -> Unit) {
        error.value = null
        viewModelScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                diagnostics.recordApplicationFailure("share.lan", failure)
                // A failed transfer already owns the localized banner.
                if (problem == ShareProblem.Send &&
                    lan.transferState.value is ShareTransferState.Error
                ) {
                    return@launch
                }
                val text = if (failure.message.isNullOrBlank()) {
                    null
                } else {
                    ShareErrorPresenter.userDetail(
                        failure.toUserMessage(),
                    )
                }
                error.value = ShareFeedback(problem, text)
            }
        }
    }
}
