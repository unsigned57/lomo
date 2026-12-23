package com.lomo.app.feature.share

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lomo.domain.model.ShareTransferState

sealed interface LanSharePermissionState {
    data object Unrequested : LanSharePermissionState
    data object Denied : LanSharePermissionState
    data object Granted : LanSharePermissionState
}

enum class ShareProblem { ContentUnavailable, Disabled, Send, Rename, Reset }

data class ShareFeedback(val problem: ShareProblem, val detail: String? = null)

data class ShareScreenUiState(
    val memoContent: String,
    val discovery: LanDiscoveryUiState = LanDiscoveryUiState(),
    val transferState: ShareTransferState = ShareTransferState.Idle,
    val deviceName: String = "",
    val operationError: ShareFeedback? = null,
)

@Stable
class ShareScreenLocalState {
    var deviceNameInput by mutableStateOf("")
    var isDeviceNameFieldFocused by mutableStateOf(false)

    fun canSaveDeviceName(currentDeviceName: String): Boolean = deviceNameInput.trim() != currentDeviceName.trim()
}
