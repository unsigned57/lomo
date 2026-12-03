package com.lomo.data.worker

import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.data.engine.sync.RemoteSyncBoundaryFailure
import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.data.engine.sync.RemoteSyncRetryDisposition
import com.lomo.data.engine.sync.RemoteSyncRetryHint
import com.lomo.data.engine.sync.RustSyncSecretSupplier
import com.lomo.data.engine.sync.SecretMaterialSource
import com.lomo.data.engine.sync.mapNativeSyncFailure
import com.lomo.data.engine.sync.toBridgeConfig
import com.lomo.data.engine.sync.toFacts
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.domain.model.GitMediaConflictChoice
import com.lomo.domain.model.GitMediaConflictPage
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.GitMediaSyncStatus
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.repository.GitMediaSyncConfiguration
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.SyncConflictPathStatusDto
import com.lomo.nativebridge.SyncConflictResolutionDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class GitMediaSyncCompanion(
    private val dataStore: LomoDataStore,
    private val engine: ManagedEngineSession,
    private val secrets: RustSyncSecretSupplier,
    identityMaterial: SecretMaterialSource,
    private val dispatchers: DispatcherProvider,
    private val scheduler: RustSyncScheduler,
    private val workspace: WorkspaceFilesystemRoot,
) : GitMediaSyncConfiguration {
    private val inputFactory = RustSyncCycleInputFactory(dataStore, identityMaterial)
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
            val provider = provider.first()
            val request = conflictRequest(provider)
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
                require(
                    page.provider == provider.first() && path in page.paths,
                ) { "Attachment conflict selection expired." }
                val request = conflictRequest(page.provider)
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

    private suspend fun conflictRequest(provider: GitMediaSyncProvider): RemoteSyncCycleRequest {
        val root = requireNotNull(workspace.absolutePathOrNull()) { "Attachment sync requires a Direct workspace." }
        val backend = when (provider) {
            GitMediaSyncProvider.WebDav -> SyncBackendType.WEBDAV

            GitMediaSyncProvider.S3 -> SyncBackendType.S3

            GitMediaSyncProvider.Disabled,
            GitMediaSyncProvider.GitSmallMedia,
            -> error("Choose WebDAV or S3 to view object-storage conflicts.")
        }
        val input = requireNotNull(
            inputFactory.resolveCycleInput(backend, root),
        ) { "Complete the provider configuration." }
        val work = RustSyncWorker.resolveWorkRequest(input)
        val identity = requireNotNull(
            work.identityFieldKey?.let(secrets::identityUtf8),
        ) { "Provider identity is unavailable." }
        return work.toMediaRequest(identity)
    }

    suspend fun runCycle(
        workspaceRoot: String,
        selection: GitMediaSyncProvider,
        coldAudit: Boolean,
    ): RemoteSyncRetryHint? = withContext(dispatchers.io) {
        mutation.withLock {
            if (provider.first() != selection) return@withLock null
            when (selection) {
                GitMediaSyncProvider.Disabled, GitMediaSyncProvider.GitSmallMedia -> null
                GitMediaSyncProvider.WebDav -> runProvider(workspaceRoot, SyncBackendType.WEBDAV, coldAudit)
                GitMediaSyncProvider.S3 -> runProvider(workspaceRoot, SyncBackendType.S3, coldAudit)
            }
        }
    }

    private suspend fun runProvider(
        workspaceRoot: String,
        backend: SyncBackendType,
        coldAudit: Boolean,
    ): RemoteSyncRetryHint {
        mutableStatus.value = GitMediaSyncStatus.Running
        return try {
            val input = inputFactory.resolveCycleInput(backend, workspaceRoot)
            val work = input?.let(RustSyncWorker::resolveWorkRequest)
            val identity = work?.identityFieldKey?.let(secrets::identityUtf8)
            val lease = work?.secretFieldKey?.let { secrets.issueLease(it, work.leaseTtlMillis) }
            if (work == null || identity.isNullOrBlank() || lease == null) {
                mutableStatus.value = GitMediaSyncStatus.NeedsConfiguration
                RemoteSyncRetryHint(RemoteSyncRetryDisposition.AfterUserAction)
            } else {
                runLeasedCycle(work, identity, lease.leaseId, coldAudit)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (failure: RemoteSyncBoundaryFailure) {
            mutableStatus.value = GitMediaSyncStatus.Failed(failure.diagnostic)
            RustSyncRetryPolicy.hintFromBoundaryFailure(failure)
        } catch (failure: Exception) {
            mutableStatus.value = GitMediaSyncStatus.Failed(failure.message ?: failure.javaClass.simpleName)
            RemoteSyncRetryHint(RemoteSyncRetryDisposition.Transient)
        } finally {
            if (mutableStatus.value == GitMediaSyncStatus.Running) mutableStatus.value = GitMediaSyncStatus.Idle
        }
    }

    private fun runLeasedCycle(
        work: RustSyncWorkRequest,
        identity: String,
        leaseId: String,
        coldAudit: Boolean,
    ): RemoteSyncRetryHint {
        val request = work.toMediaRequest(identity)
        try {
            val summary = mapNativeSyncFailure {
                engine.runMediaSync(work.workspaceRoot, request.toBridgeConfig(), leaseId, coldAudit)
            }.toFacts()
            mutableStatus.value = if (summary.openConflictPaths > 0) {
                GitMediaSyncStatus.Conflicts(summary.openConflictPaths)
            } else {
                GitMediaSyncStatus.Completed
            }
            return RemoteSyncRetryHint(RemoteSyncRetryDisposition.fromWire(summary.retryDisposition))
        } finally {
            try {
                secrets.revokeLease(leaseId)
            } catch (failure: RemoteSyncBoundaryFailure) {
                Timber.w("Media sync secret lease revocation failed code=%s", failure.code)
            }
        }
    }

    private fun RustSyncWorkRequest.toMediaRequest(identity: String) = RemoteSyncCycleRequest(
        workspaceRoot = workspaceRoot,
        backendKind = backendKind,
        endpointUrl = endpointUrl,
        identity = identity,
        s3Bucket = s3Bucket,
        s3Prefix = s3Prefix,
        s3Region = s3Region,
        remoteDatasetId = remoteDatasetId,
    )
}
