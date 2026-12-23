package com.lomo.domain.repository

import kotlinx.coroutines.flow.Flow

interface RemoteSyncSchedule {
    fun getAutoSyncEnabled(): Flow<Boolean>
    fun getAutoSyncInterval(): Flow<String>
    fun getSyncOnRefreshEnabled(): Flow<Boolean>
    fun observeLastSyncTimeMillis(): Flow<Long?>
}

interface RemoteSyncScheduleMutation {
    suspend fun setAutoSyncEnabled(enabled: Boolean)
    suspend fun setAutoSyncInterval(interval: String)
    suspend fun setSyncOnRefreshEnabled(enabled: Boolean)
}
