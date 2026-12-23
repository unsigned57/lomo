package com.lomo.data.worker

import androidx.datastore.preferences.core.Preferences
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.data.engine.sync.RemoteSyncBoundaryFailure
import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.data.engine.sync.RemoteSyncRetryDisposition
import com.lomo.data.engine.sync.RustSyncSecretSupplier
import com.lomo.data.engine.sync.mapNativeSyncFailure
import com.lomo.data.engine.sync.releaseLease
import com.lomo.data.engine.sync.toBridgeConfig
import com.lomo.data.engine.sync.toFacts
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.StoredSettings
import com.lomo.data.sync.remoteSyncTarget
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.GitMediaConflictChoice
import com.lomo.domain.model.GitMediaConflictPage
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.GitMediaSyncStatus
import com.lomo.domain.model.identityField
import com.lomo.domain.model.secretField
import com.lomo.domain.repository.GitMediaSyncConfiguration
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.SyncConflictPathStatusDto
import com.lomo.nativebridge.SyncConflictResolutionDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class GitMediaSyncCompanion(
    private val dataStore: LomoDataStore,
    private val engine: ManagedEngineSession,
    private val secrets: RustSyncSecretSupplier,
    private val dispatchers: DispatcherProvider,
    private val scheduler: RustSyncScheduler,
    private val workspace: WorkspaceFilesystemRoot,
) : GitMediaSyncConfiguration {
    private val mutation = Mutex()
    private val mutableStatus = MutableStateFlow<GitMediaSyncStatus>(GitMediaSyncStatus.Idle)
    override val status = mutableStatus.asStateFlow()
    override val provider = dataStore.gitMediaSyncProvider.map(GitMediaSyncProvider::valueOf)

    override suspend fun selectProvider(provider: GitMediaSyncProvider) {
        mutation.withLock {
            dataStore.setGitMediaSyncProvider(provider.name)
            mutableStatus.value = GitMediaSyncStatus.Idle
        }
        scheduler.reschedule()
    }

    override suspend fun conflicts(cursor: UInt): GitMediaConflictPage = withContext(dispatchers.io) {
        mutation.withLock {
            val stored = dataStore.readPreferences()
            val provider = stored.mediaProvider()
            val request = conflictRequest(stored, provider)
            val page = mapNativeSyncFailure {
                engine.mediaSyncConflicts(request.workspaceRoot, request.toBridgeConfig(), cursor)
            }
            GitMediaConflictPage(
                provider = provider,
                sessionId = page.sessionId,
                revision = page.conflictRevision,
                paths = page.items.filter { it.status == SyncConflictPathStatusDto.OPEN }.map { it.path },
                nextCursor = page.nextCursor,
            )
        }
    }

    override suspend fun resolve(page: GitMediaConflictPage, path: String, choice: GitMediaConflictChoice) =
        withContext(dispatchers.io) {
            mutation.withLock {
                val stored = dataStore.readPreferences()
                require(page.provider == stored.mediaProvider() && path in page.paths) {
                    "Attachment conflict selection expired."
                }
                val request = conflictRequest(stored, page.provider)
                val kind = when (choice) {
                    GitMediaConflictChoice.KeepLocal -> "keep_local"
                    GitMediaConflictChoice.KeepRemote -> "keep_remote"
                }
                mapNativeSyncFailure {
                    val current = engine.mediaSyncConflicts(request.workspaceRoot, request.toBridgeConfig(), 0u)
                    require(page.sessionId == current.sessionId && page.revision == current.conflictRevision) {
                        "Attachment conflict selection expired."
                    }
                    engine.resolveMediaSyncConflict(
                        request.workspaceRoot,
                        request.toBridgeConfig(),
                        page.revision,
                        SyncConflictResolutionDto(path, kind, null),
                    )
                }
            }
        }

    private fun Preferences.mediaProvider() = GitMediaSyncProvider.valueOf(
        StoredSettings.gitMediaSyncProvider.read(this),
    )

    private fun GitMediaSyncProvider.account() = when (this) {
        GitMediaSyncProvider.WebDav -> CredentialProvider.WEBDAV

        GitMediaSyncProvider.S3 -> CredentialProvider.S3

        GitMediaSyncProvider.Disabled, GitMediaSyncProvider.GitSmallMedia ->
            error("Choose WebDAV or S3 to view object-storage conflicts.")
    }

    private fun conflictRequest(stored: Preferences, selection: GitMediaSyncProvider): RemoteSyncCycleRequest {
        val root = requireNotNull(workspace.absolutePathOrNull()) { "Attachment sync requires a Direct workspace." }
        val account = selection.account()
        val target = requireNotNull(stored.remoteSyncTarget(account, root)) { "Complete the provider configuration." }
        val identity = secrets.identityUtf8(account.identityField().name)
        require(!identity.isNullOrBlank()) { "Provider identity is unavailable." }
        return target.copy(identity = identity)
    }

    suspend fun runCycle(
        workspaceRoot: String,
        selection: GitMediaSyncProvider,
        coldAudit: Boolean,
    ): RemoteSyncRetryDisposition? = withContext(dispatchers.io) {
        mutation.withLock {
            val stored = dataStore.syncPreferences() ?: return@withLock null
            if (!selection.usesObjectStorage || stored.mediaProvider() != selection) return@withLock null
            val account = selection.account()
            runProvider(stored.remoteSyncTarget(account, workspaceRoot), account, coldAudit)
        }
    }

    private fun runProvider(
        target: RemoteSyncCycleRequest?,
        account: CredentialProvider,
        coldAudit: Boolean,
    ): RemoteSyncRetryDisposition {
        mutableStatus.value = GitMediaSyncStatus.Running
        return try {
            if (target == null) return needsConfiguration()
            val identity = secrets.identityUtf8(account.identityField().name)
            if (identity.isNullOrBlank()) return needsConfiguration()
            val request = target.copy(identity = identity)
            val lease = secrets.issueLease(account.secretField().name, RustSyncWorkRequest.DEFAULT_LEASE_TTL_MILLIS)
                ?: return needsConfiguration()
            runLeasedCycle(request, lease.leaseId, coldAudit)
        } catch (error: CancellationException) {
            throw error
        } catch (failure: RemoteSyncBoundaryFailure) {
            mutableStatus.value = GitMediaSyncStatus.Failed(failure.diagnostic)
            RemoteSyncRetryDisposition.fromWire(failure.retryDisposition)
        } catch (failure: Exception) {
            mutableStatus.value = GitMediaSyncStatus.Failed(failure.message ?: failure.javaClass.simpleName)
            RemoteSyncRetryDisposition.Transient
        } finally {
            if (mutableStatus.value == GitMediaSyncStatus.Running) mutableStatus.value = GitMediaSyncStatus.Idle
        }
    }

    private fun needsConfiguration(): RemoteSyncRetryDisposition {
        mutableStatus.value = GitMediaSyncStatus.NeedsConfiguration
        return RemoteSyncRetryDisposition.AfterUserAction
    }

    private fun runLeasedCycle(
        request: RemoteSyncCycleRequest,
        leaseId: String,
        coldAudit: Boolean,
    ): RemoteSyncRetryDisposition {
        try {
            val summary = mapNativeSyncFailure {
                engine.runMediaSync(request.workspaceRoot, request.toBridgeConfig(), leaseId, coldAudit)
            }.toFacts()
            mutableStatus.value = if (summary.openConflictPaths > 0) {
                GitMediaSyncStatus.Conflicts(summary.openConflictPaths)
            } else {
                GitMediaSyncStatus.Completed
            }
            return RemoteSyncRetryDisposition.fromWire(summary.retryDisposition)
        } finally {
            secrets.releaseLease(leaseId)
        }
    }
}
