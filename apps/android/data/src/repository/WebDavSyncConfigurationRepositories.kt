package com.lomo.data.repository

import com.lomo.data.engine.sync.RustSyncCycleStatusStore
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.security.DefaultCredentialRepository
import com.lomo.data.sync.SyncIdentityResetPolicy
import com.lomo.data.sync.webDavEndpoint
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.WebDavProvider
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.repository.SecuritySessionPolicy
import com.lomo.domain.repository.WebDavSyncConfigurationMutationRepository
import com.lomo.domain.repository.WebDavSyncConfigurationRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform

class WebDavSyncConfigurationRepositoryImpl(
    private val dataStore: LomoDataStore,
    private val credentialRepository: CredentialRepository,
    private val securitySessionPolicy: SecuritySessionPolicy,
    private val cycleStatus: RustSyncCycleStatusStore,
) : WebDavSyncConfigurationRepository {
    override fun isWebDavSyncEnabled(): Flow<Boolean> = dataStore.webDavSyncEnabled

    override fun getProvider(): Flow<WebDavProvider> = dataStore.webDavProvider.map(::webDavProviderFromPreference)

    override fun getBaseUrl(): Flow<String?> = dataStore.webDavBaseUrl

    override fun getEndpointUrl(): Flow<String?> = dataStore.webDavEndpointUrl

    override fun getUsername(): Flow<String?> = credentialRepository
        .observeCredentialState(CredentialProvider.WEBDAV)
        .transform {
            emit(credentialRepository.readWebDavUsernameForDisplay(securitySessionPolicy))
        }

    override fun getAutoSyncEnabled(): Flow<Boolean> = dataStore.webDavAutoSyncEnabled

    override fun getAutoSyncInterval(): Flow<String> = dataStore.webDavAutoSyncInterval

    override fun getSyncOnRefreshEnabled(): Flow<Boolean> = dataStore.webDavSyncOnRefresh

    /**
     * Last-successful sync timestamp from the durable cycle record (`cycle_state.rec`).
     * The `webDavLastSyncTime` DataStore write path is retired.
     */
    override fun observeLastSyncTimeMillis(): Flow<Long?> =
        cycleStatus.observe().map { status -> status?.lastSuccessfulAtMs }
}

/**
 * WebDAV config writes. The resolved endpoint (`endpointUrl`, falling back to `baseUrl`) and
 * the username are canonical remote identity (`SyncBackendConfig::canonical_identity`):
 * changing either invalidates the durable `.lomo/sync/v1` tree minted under the old identity,
 * so [SyncIdentityResetPolicy] disposes it before the write lands. Re-writing the stored
 * value, a shadowed `baseUrl`, and non-identity settings (provider label, password, autosync)
 * leave durable state untouched.
 */
internal class WebDavSyncConfigurationMutationRepositoryImpl(
    private val dataStore: LomoDataStore,
    private val credentialRepository: DefaultCredentialRepository,
    private val identityReset: SyncIdentityResetPolicy,
) : WebDavSyncConfigurationMutationRepository {
    override suspend fun setProvider(provider: WebDavProvider) {
        dataStore.updateWebDavProvider(provider.preferenceValue)
    }

    override suspend fun setBaseUrl(url: String) {
        val base = url.trim()
        resetIfEndpointChanges { endpoint, _ -> webDavEndpoint(endpoint, base) }
        dataStore.updateWebDavBaseUrl(base)
    }

    override suspend fun setEndpointUrl(url: String) {
        val endpoint = url.trim()
        resetIfEndpointChanges { _, base -> webDavEndpoint(endpoint, base) }
        dataStore.updateWebDavEndpointUrl(endpoint)
    }

    private suspend fun resetIfEndpointChanges(updated: (String?, String?) -> String) {
        val stored = dataStore.readPreferences()
        val endpoint = stored[LomoDataStoreKeys.WEBDAV_ENDPOINT_URL]
        val base = stored[LomoDataStoreKeys.WEBDAV_BASE_URL]
        if (webDavEndpoint(endpoint, base) != updated(endpoint, base)) {
            identityReset.resetIdentityScopedSyncState()
        }
    }

    override suspend fun setUsername(username: String) {
        credentialRepository.updateIdentity(CredentialProvider.WEBDAV, username) {
            identityReset.resetIdentityScopedSyncState()
        }
    }

    override suspend fun setAutoSyncEnabled(enabled: Boolean) {
        dataStore.updateWebDavAutoSyncEnabled(enabled)
    }

    override suspend fun setAutoSyncInterval(interval: String) {
        dataStore.updateWebDavAutoSyncInterval(interval)
    }

    override suspend fun setSyncOnRefreshEnabled(enabled: Boolean) {
        dataStore.updateWebDavSyncOnRefresh(enabled)
    }
}

internal val WebDavProvider.preferenceValue: String
    get() = name.lowercase(java.util.Locale.ROOT)

internal fun webDavProviderFromPreference(value: String): WebDavProvider =
    WebDavProvider.entries.firstOrNull { it.preferenceValue == value.lowercase(java.util.Locale.ROOT) }
        ?: WebDavProvider.NUTSTORE

internal suspend fun CredentialRepository.readWebDavUsernameForDisplay(
    securitySessionPolicy: SecuritySessionPolicy,
): String? = when (
    val result =
        readSecret(
            field = CredentialField.WEBDAV_USERNAME,
            authorization = securitySessionPolicy.authorizeCredentialRead(),
        )
) {
    CredentialSecretReadResult.Missing -> null
    is CredentialSecretReadResult.Present -> result.value
    CredentialSecretReadResult.Unreadable -> null
    is CredentialSecretReadResult.Unauthorized -> null
}
