package com.lomo.app.testing.fakes

import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.repository.WebDavSyncRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class FakeWebDavSyncRepository : WebDavSyncRepository {
    private val _isWebDavSyncEnabled = MutableStateFlow(false)
    private val _syncOnRefreshEnabled = MutableStateFlow(false)

    fun updateWebDavSyncEnabled(enabled: Boolean) {
        _isWebDavSyncEnabled.value = enabled
    }

    fun updateSyncOnRefreshEnabled(enabled: Boolean) {
        _syncOnRefreshEnabled.value = enabled
    }

    override fun isWebDavSyncEnabled(): Flow<Boolean> = _isWebDavSyncEnabled.asStateFlow()
    override fun getSyncOnRefreshEnabled(): Flow<Boolean> = _syncOnRefreshEnabled.asStateFlow()

    override suspend fun setSyncOnRefreshEnabled(enabled: Boolean) {
        _syncOnRefreshEnabled.value = enabled
    }

    override fun getProvider(): Flow<com.lomo.domain.model.WebDavProvider> = MutableStateFlow(
        com.lomo.domain.model.WebDavProvider.NUTSTORE,
    )
    override suspend fun setProvider(provider: com.lomo.domain.model.WebDavProvider) {}
    override fun getBaseUrl(): Flow<String?> = MutableStateFlow(null)
    override suspend fun setBaseUrl(url: String) {}
    override fun getEndpointUrl(): Flow<String?> = MutableStateFlow(null)
    override suspend fun setEndpointUrl(url: String) {}
    override fun getUsername(): Flow<String?> = MutableStateFlow(null)
    override suspend fun setUsername(username: String) {}
    override fun getAutoSyncEnabled(): Flow<Boolean> = MutableStateFlow(false)
    override suspend fun setAutoSyncEnabled(enabled: Boolean) {}
    override fun getAutoSyncInterval(): Flow<String> = MutableStateFlow("15m")
    override suspend fun setAutoSyncInterval(interval: String) {}
    override fun observeLastSyncTimeMillis(): Flow<Long?> = MutableStateFlow(null)

    override suspend fun sync(operation: UnifiedSyncOperation) = UnifiedSyncResult.Success(backendType, "")

    override suspend fun testConnection() = UnifiedSyncResult.Success(backendType, "")

    override fun syncState(): Flow<UnifiedSyncState> = MutableStateFlow(UnifiedSyncState.Idle)
}
