package com.lomo.data.repository

import com.lomo.data.engine.sync.RemoteSyncBoundaryFailure
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.engine.sync.RustSyncCycleStatusStore
import com.lomo.data.engine.sync.RustSyncSecretSupplier
import com.lomo.data.engine.sync.releaseLease
import com.lomo.data.engine.sync.toUnifiedSyncState
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.sync.remoteSyncTarget
import com.lomo.data.worker.RustSyncScheduler
import com.lomo.data.worker.SyncAdmission
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.GitSyncErrorCode
import com.lomo.domain.model.UnifiedSyncError
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.model.identityField
import com.lomo.domain.model.secretField
import com.lomo.domain.repository.GitSyncConfigurationMutationRepository
import com.lomo.domain.repository.GitSyncConfigurationRepository
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.repository.RemoteSyncProvider
import com.lomo.domain.repository.S3SyncConfigurationMutationRepository
import com.lomo.domain.repository.S3SyncConfigurationRepository
import com.lomo.domain.repository.S3SyncRepository
import com.lomo.domain.repository.WebDavSyncConfigurationMutationRepository
import com.lomo.domain.repository.WebDavSyncConfigurationRepository
import com.lomo.domain.repository.WebDavSyncRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private const val PROBE_LEASE_TTL_MS: Long = 30_000

internal class RemoteSyncCommands(
    private val settings: LomoDataStore,
    private val scheduler: RustSyncScheduler,
    private val remote: RemoteSyncRepository,
    private val secrets: RustSyncSecretSupplier,
    private val cycle: RustSyncCycleStatusStore,
    private val dispatchers: DispatcherProvider,
) {
    fun observe(provider: CredentialProvider): Flow<UnifiedSyncState> =
        cycle.observe().map { it.toUnifiedSyncState(provider.backend) }

    suspend fun enqueue(provider: CredentialProvider): UnifiedSyncResult = when (scheduler.enqueueOneShot(provider)) {
        SyncAdmission.ACCEPTED -> UnifiedSyncResult.Accepted(provider.backend, "${provider.displayName} sync enqueued")
        SyncAdmission.NO_DIRECT_ROOT -> provider.directPathRequired()
        SyncAdmission.NOT_CONFIGURED -> provider.notConfigured()
    }

    suspend fun testConnection(provider: CredentialProvider): UnifiedSyncResult.Immediate = withContext(
        dispatchers.io,
    ) {
        val root = cycle.workspaceRootPath() ?: return@withContext provider.directPathRequired()
        val target = settings.syncPreferences()?.remoteSyncTarget(provider, root)
            ?: return@withContext provider.notConfigured()
        try {
            val identity = secrets.identityUtf8(provider.identityField().name).orEmpty()
            val lease = secrets.issueLease(provider.secretField().name, PROBE_LEASE_TTL_MS)
            if (lease == null && provider != CredentialProvider.GIT) return@withContext provider.notConfigured()
            try {
                val probe = remote.probeBackend(
                    target.copy(identity = identity, secretLeaseId = lease?.leaseId, applyRemote = false),
                )
                val snapshot = if (provider == CredentialProvider.GIT && probe.snapshotRevisionPresent) {
                    " (snapshot revision present)"
                } else {
                    ""
                }
                UnifiedSyncResult.Success(
                    provider.backend,
                    "connected: ${probe.listedEntryCount} remote entries$snapshot",
                )
            } finally {
                lease?.let { secrets.releaseLease(it.leaseId) }
            }
        } catch (failure: RemoteSyncBoundaryFailure) {
            provider.failure(failure)
        }
    }

    suspend fun resetGitRepository(): UnifiedSyncResult.Immediate = withContext(dispatchers.io) {
        val provider = CredentialProvider.GIT
        val root = cycle.workspaceRootPath() ?: return@withContext provider.directPathRequired()
        try {
            remote.resetControlTree(root)
            UnifiedSyncResult.Success(provider.backend, "Sync state reset; next sync runs a first takeover")
        } catch (failure: RemoteSyncBoundaryFailure) {
            provider.failure(failure)
        }
    }

    private fun CredentialProvider.notConfigured() = UnifiedSyncResult.NotConfigured(
        backend,
        UnifiedSyncError(backend, "$displayName sync is not configured", providerCode = "NOT_CONFIGURED"),
    )

    private fun CredentialProvider.directPathRequired(): UnifiedSyncResult.Error {
        val code = if (this == CredentialProvider.GIT) GitSyncErrorCode.DIRECT_PATH_REQUIRED.name else "UNKNOWN"
        val detail = "$displayName sync requires a direct local directory path"
        return UnifiedSyncResult.Error(backend, UnifiedSyncError(backend, detail, providerCode = code))
    }

    private fun CredentialProvider.failure(failure: RemoteSyncBoundaryFailure) = UnifiedSyncResult.Error(
        backend,
        UnifiedSyncError(backend, failure.diagnostic.ifBlank { failure.code }, failure, "UNKNOWN"),
    )
}

internal abstract class RemoteSyncFacade(protected val commands: RemoteSyncCommands) : RemoteSyncProvider {
    final override fun syncState(): Flow<UnifiedSyncState> = commands.observe(credentialProvider)

    final override suspend fun sync(operation: UnifiedSyncOperation): UnifiedSyncResult =
        commands.enqueue(credentialProvider)

    final override suspend fun testConnection(): UnifiedSyncResult.Immediate =
        commands.testConnection(credentialProvider)
}

internal class GitRemoteSyncFacade(
    configuration: GitSyncConfigurationRepository,
    mutation: GitSyncConfigurationMutationRepository,
    commands: RemoteSyncCommands,
) : RemoteSyncFacade(commands),
    GitSyncRepository,
    GitSyncConfigurationRepository by configuration,
    GitSyncConfigurationMutationRepository by mutation {
    override suspend fun resetRepository(): UnifiedSyncResult.Immediate = commands.resetGitRepository()
}

internal class WebDavRemoteSyncFacade(
    configuration: WebDavSyncConfigurationRepository,
    mutation: WebDavSyncConfigurationMutationRepository,
    commands: RemoteSyncCommands,
) : RemoteSyncFacade(commands),
    WebDavSyncRepository,
    WebDavSyncConfigurationRepository by configuration,
    WebDavSyncConfigurationMutationRepository by mutation

internal class S3RemoteSyncFacade(
    configuration: S3SyncConfigurationRepository,
    mutation: S3SyncConfigurationMutationRepository,
    commands: RemoteSyncCommands,
) : RemoteSyncFacade(commands),
    S3SyncRepository,
    S3SyncConfigurationRepository by configuration,
    S3SyncConfigurationMutationRepository by mutation
