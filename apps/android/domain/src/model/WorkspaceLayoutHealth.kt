package com.lomo.domain.model

data class WorkspaceLayoutHealth(
    val sharded: Boolean,
    val rootJournals: Long,
    val flatImages: Long,
    val shouldMigrate: Boolean,
)
