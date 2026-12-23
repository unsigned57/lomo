package com.lomo.domain.testing.fakes

import com.lomo.domain.repository.SecurityPreferencesRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class FakePreferencesRepository :
    SecurityPreferencesRepository,
    SyncInboxPreferencesRepository {
    private val appLockEnabled = MutableStateFlow(false)
    private val checkUpdatesOnStartupEnabled = MutableStateFlow(true)
    private val syncInboxEnabled = MutableStateFlow(true)

    override fun isAppLockEnabled(): Flow<Boolean> = appLockEnabled.asStateFlow()

    override suspend fun setAppLockEnabled(enabled: Boolean) {
        appLockEnabled.value = enabled
    }

    override fun isCheckUpdatesOnStartupEnabled(): Flow<Boolean> = checkUpdatesOnStartupEnabled.asStateFlow()

    override suspend fun setCheckUpdatesOnStartup(enabled: Boolean) {
        checkUpdatesOnStartupEnabled.value = enabled
    }

    override fun isSyncInboxEnabled(): Flow<Boolean> = syncInboxEnabled.asStateFlow()

    override suspend fun setSyncInboxEnabled(enabled: Boolean) {
        syncInboxEnabled.value = enabled
    }
}
