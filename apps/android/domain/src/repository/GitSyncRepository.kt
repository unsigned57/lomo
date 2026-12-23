package com.lomo.domain.repository

import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.UnifiedSyncResult
import kotlinx.coroutines.flow.Flow

interface GitSyncConfigurationRepository : RemoteSyncSchedule {
    fun isGitSyncEnabled(): Flow<Boolean>

    fun getRemoteUrl(): Flow<String?>

    fun getBranch(): Flow<String>
}

interface GitSyncConnectionMutationRepository {
    suspend fun setRemoteUrl(url: String)

    suspend fun setBranch(branch: String)
}

interface GitSyncAuthorMutationRepository {
    suspend fun setAuthorInfo(name: String, email: String)

    fun getAuthorName(): Flow<String>

    fun getAuthorEmail(): Flow<String>
}

interface GitSyncConfigurationMutationRepository :
    GitSyncConnectionMutationRepository,
    GitSyncAuthorMutationRepository,
    RemoteSyncScheduleMutation

interface GitSyncRepository :
    GitSyncConfigurationRepository,
    GitSyncConfigurationMutationRepository,
    RemoteSyncProvider {
    override val credentialProvider: CredentialProvider get() = CredentialProvider.GIT
    override fun isEnabled(): Flow<Boolean> = isGitSyncEnabled()

    /** The next sync after a successful reset starts without a local baseline. */
    suspend fun resetRepository(): UnifiedSyncResult.Immediate
}
