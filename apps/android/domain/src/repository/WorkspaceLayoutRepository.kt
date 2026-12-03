package com.lomo.domain.repository

import com.lomo.domain.model.WorkspaceLayoutHealth
interface WorkspaceLayoutRepository {
    suspend fun inspect(): WorkspaceLayoutHealth

    suspend fun migrate(): WorkspaceLayoutHealth
}
