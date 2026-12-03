package com.lomo.domain.model

enum class GitMediaSyncProvider {
    Disabled,
    GitSmallMedia,
    WebDav,
    S3,
    ;

    val usesObjectStorage: Boolean
        get() = this == WebDav || this == S3
}

sealed interface GitMediaSyncStatus {
    data object Idle : GitMediaSyncStatus
    data object Running : GitMediaSyncStatus
    data object Completed : GitMediaSyncStatus
    data class Conflicts(val count: Int) : GitMediaSyncStatus
    data object NeedsConfiguration : GitMediaSyncStatus
    data class Failed(val diagnostic: String) : GitMediaSyncStatus
}

data class GitMediaConflictPage(
    val provider: GitMediaSyncProvider,
    val sessionId: String,
    val revision: ULong,
    val paths: List<String>,
    val nextCursor: UInt?,
)

enum class GitMediaConflictChoice {
    KeepLocal,
    KeepRemote,
}
