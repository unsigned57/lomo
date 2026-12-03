package com.lomo.domain.model

sealed interface WorkspaceMirrorStatus {
    data object Idle : WorkspaceMirrorStatus
    data class Awaiting(val peerId: String) : WorkspaceMirrorStatus
    data object Receiving : WorkspaceMirrorStatus
    data object Cancelling : WorkspaceMirrorStatus
    data object Sending : WorkspaceMirrorStatus
    data object Complete : WorkspaceMirrorStatus
    data class Failed(val diagnostic: String) : WorkspaceMirrorStatus
}
