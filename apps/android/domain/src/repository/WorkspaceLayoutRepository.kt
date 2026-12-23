package com.lomo.domain.repository

import com.lomo.domain.model.WorkspaceLayoutHealth
import com.lomo.domain.model.WorkspaceLayoutMigrationProgress

interface WorkspaceLayoutRepository {
    suspend fun inspect(): WorkspaceLayoutHealth

    suspend fun chooseInitial(sharded: Boolean)

    suspend fun migrate(): WorkspaceLayoutHealth

    suspend fun migrationProgress(): WorkspaceLayoutMigrationProgress
}
