package com.lomo.domain.model

enum class WorkspaceLayoutMigrationPhase {
    IDLE,
    SCANNING,
    PLANNING,
    COPYING_MEDIA,
    UPDATING_NOTES,
    CLEANING_UP,
    REBUILDING_INDEX,
    ;

    companion object {
        fun fromCode(code: Int): WorkspaceLayoutMigrationPhase = entries.getOrNull(code) ?: IDLE
    }
}

data class WorkspaceLayoutMigrationProgress(
    val phase: WorkspaceLayoutMigrationPhase = WorkspaceLayoutMigrationPhase.IDLE,
    val completed: Long = 0L,
    val total: Long = 0L,
) {
    val fraction: Float?
        get() = if (total > 0L) (completed.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
}

data class WorkspaceLayoutHealth(
    val canChoose: Boolean,
    val sharded: Boolean,
    val rootJournals: Long,
    val flatImages: Long,
    val shouldMigrate: Boolean,
)
