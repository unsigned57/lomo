package com.lomo.domain.usecase

import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.repository.RemoteSyncProvider
import com.lomo.domain.repository.RemoteSyncSchedule
import com.lomo.domain.repository.SyncPolicyRepository

/** Enabling a remote or changing its schedule must also publish the new scheduling policy. */
sealed class RemoteSyncSettings(
    private val remote: RemoteSyncProvider,
    private val policy: SyncPolicyRepository,
    private val sync: SyncAndRebuildUseCase,
) : RemoteSyncSchedule {
    val credentialProvider get() = remote.credentialProvider

    fun isEnabled() = remote.isEnabled()

    fun syncState() = remote.syncState()

    suspend fun testConnection() = remote.testConnection()

    suspend fun updateSyncEnabled(enabled: Boolean) {
        policy.setRemoteSyncBackend(if (enabled) remote.backendType else SyncBackendType.NONE)
        policy.applyRemoteSyncPolicy()
    }

    suspend fun updateAutoSyncEnabled(enabled: Boolean) {
        remote.setAutoSyncEnabled(enabled)
        policy.applyRemoteSyncPolicy()
    }

    suspend fun updateAutoSyncInterval(interval: String) {
        remote.setAutoSyncInterval(interval)
        policy.applyRemoteSyncPolicy()
    }

    suspend fun updateSyncOnRefreshEnabled(enabled: Boolean) = remote.setSyncOnRefreshEnabled(enabled)

    suspend fun triggerSyncNow() = sync(forceSync = true)
}
