package com.lomo.domain.repository

import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.WebDavProvider
import kotlinx.coroutines.flow.Flow

interface WebDavSyncConfigurationRepository : RemoteSyncSchedule {
    fun isWebDavSyncEnabled(): Flow<Boolean>

    fun getProvider(): Flow<WebDavProvider>

    fun getBaseUrl(): Flow<String?>

    fun getEndpointUrl(): Flow<String?>

    fun getUsername(): Flow<String?>
}

interface WebDavSyncConnectionMutationRepository {
    suspend fun setProvider(provider: WebDavProvider)

    suspend fun setBaseUrl(url: String)

    suspend fun setEndpointUrl(url: String)

    suspend fun setUsername(username: String)
}

interface WebDavSyncConfigurationMutationRepository :
    WebDavSyncConnectionMutationRepository,
    RemoteSyncScheduleMutation

interface WebDavSyncRepository :
    WebDavSyncConfigurationRepository,
    WebDavSyncConfigurationMutationRepository,
    RemoteSyncProvider {
    override val credentialProvider: CredentialProvider get() = CredentialProvider.WEBDAV
    override fun isEnabled(): Flow<Boolean> = isWebDavSyncEnabled()
}
