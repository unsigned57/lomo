package com.lomo.domain.model

data class MemoRevision(
    val revisionId: String,
    val memoId: String,
    val createdAt: Long,
    val lifecycleState: MemoRevisionLifecycleState,
    val memoContent: String,
    val isCurrent: Boolean,
)

enum class MemoRevisionLifecycleState {
    ACTIVE,
    TRASHED,
    DELETED,
}
