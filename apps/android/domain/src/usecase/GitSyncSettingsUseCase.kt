package com.lomo.domain.usecase

import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.repository.GitSyncAuthorMutationRepository
import com.lomo.domain.repository.GitSyncConfigurationRepository
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.SyncPolicyRepository

class GitSyncSettingsUseCase(
    private val gitSyncRepository: GitSyncRepository,
    syncPolicyRepository: SyncPolicyRepository,
    syncAndRebuildUseCase: SyncAndRebuildUseCase,
    private val gitRemoteUrlUseCase: GitRemoteUrlUseCase,
) : RemoteSyncSettings(gitSyncRepository, syncPolicyRepository, syncAndRebuildUseCase),
    GitSyncConfigurationRepository by gitSyncRepository,
    GitSyncAuthorMutationRepository by gitSyncRepository {
    fun isValidRemoteUrl(url: String): Boolean = gitRemoteUrlUseCase.isValid(url)
    fun isValidBranch(branch: String): Boolean = gitRemoteUrlUseCase.isValidBranch(branch)

    suspend fun updateRemoteUrl(url: String) = gitSyncRepository.setRemoteUrl(gitRemoteUrlUseCase.normalize(url))

    suspend fun updateBranch(branch: String) {
        val trimmed = branch.trim()
        require(isValidBranch(trimmed)) { "invalid git branch name" }
        gitSyncRepository.setBranch(trimmed)
    }

    suspend fun resetRepository(): UnifiedSyncResult.Immediate = gitSyncRepository.resetRepository()
}
