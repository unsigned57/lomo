package com.lomo.domain.repository

import com.lomo.domain.model.GitMediaConflictChoice
import com.lomo.domain.model.GitMediaConflictPage
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.GitMediaSyncStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface GitMediaSyncConfiguration {
    val provider: Flow<GitMediaSyncProvider>
    val status: StateFlow<GitMediaSyncStatus>

    suspend fun selectProvider(provider: GitMediaSyncProvider)

    suspend fun conflicts(cursor: UInt): GitMediaConflictPage

    suspend fun resolve(page: GitMediaConflictPage, path: String, choice: GitMediaConflictChoice)
}
