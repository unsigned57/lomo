package com.lomo.app.feature.settings

import com.lomo.app.feature.common.toUserMessage
import com.lomo.domain.model.CredentialState
import com.lomo.domain.model.GitSyncFailureException
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncError
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.model.WebDavSyncFailureException
import com.lomo.domain.usecase.RemoteSyncSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

sealed interface RemoteProviderConnectionTestState {
    data object Idle : RemoteProviderConnectionTestState

    data object Testing : RemoteProviderConnectionTestState

    data class Success(val message: String) : RemoteProviderConnectionTestState

    data class Error(val provider: SyncBackendType, val providerCode: String?, val detail: String?) :
        RemoteProviderConnectionTestState
}

data class RemoteProviderSettingsModel(
    val provider: SyncBackendType,
    val enabled: Boolean,
    val autoSyncEnabled: Boolean,
    val autoSyncInterval: String,
    val syncOnRefreshEnabled: Boolean,
    val lastSyncTime: Long,
    val syncState: UnifiedSyncState,
    val connectionTestState: RemoteProviderConnectionTestState,
    val credentials: CredentialState,
)

internal class ProviderSettingsController(
    scope: CoroutineScope,
    val settings: RemoteSyncSettings,
    credentialCoordinator: SettingsCredentialCoordinator,
) {
    private val provider = settings.credentialProvider
    private val initial = RemoteProviderSettingsModel(
        provider = provider.backend,
        credentials = CredentialState(provider, emptyList()),
        enabled = PreferenceDefaults.REMOTE_SYNC_ENABLED,
        autoSyncEnabled = PreferenceDefaults.REMOTE_AUTO_SYNC_ENABLED,
        autoSyncInterval = PreferenceDefaults.REMOTE_AUTO_SYNC_INTERVAL,
        syncOnRefreshEnabled = PreferenceDefaults.REMOTE_SYNC_ON_REFRESH,
        lastSyncTime = 0L,
        syncState = UnifiedSyncState.Idle,
        connectionTestState = RemoteProviderConnectionTestState.Idle,
    )
    private val connection = MutableStateFlow<RemoteProviderConnectionTestState>(RemoteProviderConnectionTestState.Idle)
    private val schedule = combine(
        settings.isEnabled(),
        settings.getAutoSyncEnabled(),
        settings.getAutoSyncInterval(),
        settings.getSyncOnRefreshEnabled(),
    ) { active, automatic, interval, onRefresh ->
        initial.copy(
            enabled = active,
            autoSyncEnabled = automatic,
            autoSyncInterval = interval,
            syncOnRefreshEnabled = onRefresh,
        )
    }

    val model = combine(
        schedule,
        settings.observeLastSyncTimeMillis(),
        settings.syncState(),
        credentialCoordinator.observe(provider),
        connection,
    ) { current, lastSync, status, fields, probeResult ->
        current.copy(
            lastSyncTime = lastSync ?: 0L,
            syncState = status,
            credentials = fields,
            connectionTestState = probeResult,
        )
    }.settingsStateIn(scope, initial)

    suspend fun testConnection() {
        connection.value = RemoteProviderConnectionTestState.Testing
        try {
            connection.value = when (val result = settings.testConnection()) {
                is UnifiedSyncResult.Success -> RemoteProviderConnectionTestState.Success(result.message)
                is UnifiedSyncResult.Error -> result.error.toConnectionError()
                is UnifiedSyncResult.NotConfigured -> result.error.toConnectionError()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            connection.value = when (failure) {
                is GitSyncFailureException ->
                    RemoteProviderConnectionTestState.Error(provider.backend, failure.code.name, failure.message)

                is WebDavSyncFailureException ->
                    RemoteProviderConnectionTestState.Error(provider.backend, failure.code.name, failure.message)

                else -> RemoteProviderConnectionTestState.Error(
                    provider.backend,
                    "UNKNOWN",
                    failure.toUserMessage("Failed to test ${provider.displayName} connection"),
                )
            }
        } finally {
            connection.compareAndSet(RemoteProviderConnectionTestState.Testing, RemoteProviderConnectionTestState.Idle)
        }
    }

    fun resetConnectionTestState() {
        connection.value = RemoteProviderConnectionTestState.Idle
    }
}

private fun UnifiedSyncError.toConnectionError() =
    RemoteProviderConnectionTestState.Error(provider, providerCode, message)
