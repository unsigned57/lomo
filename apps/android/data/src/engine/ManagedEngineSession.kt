package com.lomo.data.engine

import com.lomo.data.engine.lan.LanInboxWait
import com.lomo.data.engine.lan.LanMirrorPublication
import com.lomo.data.engine.store.toStoreLong
import com.lomo.data.repository.StoreInvalidationBus
import com.lomo.data.source.isContentStorageUri
import com.lomo.domain.model.DerivedIndexRebuildSummary
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.MediaDirectoryChange
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.RecoveryDiagnosticReport
import com.lomo.domain.model.RecoveryWorkspaceKind
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.model.canRebuildDerivedIndex
import com.lomo.domain.model.toDiagnosticReport
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.EngineReadinessRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Sole production owner of the Rust engine lifecycle for the process.
 *
 * Construction publishes [EngineReadiness.Opening]. When [ownsNativeEngine] owns the engine, an
 * explicit [requestEngineStart] launches one owned coroutine that opens a persisted workspace
 * engine directly, or a bootstrap engine only when no workspace is configured / restore is
 * skipped. Projection-only processes (Glance) never open native, so widget wakes do not pay
 * restore and rebuild. Native acquisition therefore never runs on the constructing thread and
 * never follows graph resolution alone. A bootstrap engine that cannot
 * be acquired leaves the session in structured `ReadOnlyRecovery` with no adapter rather than
 * failing graph construction. When a Direct/SAF
 * root is selected (or restored once from persisted settings), [activateWorkspace] runs Prepared →
 * RetiringPrevious → Committed: it opens a candidate engine, promotes it once it reaches
 * [EngineReadiness.Ready], and releases the previous owner. A still-verified previous mount
 * publishes [ProjectionFreshness.Revalidating] during prepare; commit transcribes the candidate
 * revision as [ProjectionFreshness.Verified]. Soft Recovery and hard open failure leave the previous
 * engine authoritative and restore Verified when that authority remains. Session-owned
 * recovery authority freezes readiness so a later bootstrap cannot resnapshot Recovery away after
 * cold-restore failure.
 *
 * Workspace switch orchestration is owned by domain
 * [com.lomo.domain.usecase.SwitchRootStorageUseCase]; this session exclusively owns candidate open,
 * projection rebuild, and promotion and does not race-observe selection changes after the initial
 * cold restore.
 */
internal class ManagedEngineSession(
    /**
     * Candidate-open inputs forwarded verbatim into the preparer. `sessionDateFormat` is sampled
     * at every candidate open so a settings change applies to the next session; Rust
     * `DateFormat::from_token` is the sole validator (foreign tokens fail closed at the FFI
     * boundary).
     */
    candidateOpen: CandidateOpenContext,
    private val capabilityRegistry: CapabilityRegistry,
    private val directorySettingsRepository: DirectorySettingsRepository,
    private val appScope: CoroutineScope,
    private val invalidation: StoreInvalidationBus,
    private val ownsNativeEngine: WorkspaceProcessDuty = WorkspaceProcessDuty.OWNED,
    /**
     * Blocking-lane dispatcher for candidate acquisition. Native workspace opens perform JNI
     * work and synchronous [PlatformBatchHost] callbacks that issue SAF `ContentResolver`
     * binder calls, so they must never inherit the caller's dispatcher (commonly
     * `Dispatchers.Main`) — the same law [requestEngineStart] already applies via [appScope].
     */
    override val engineDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryDelayMillis: suspend (Long) -> Unit = { millis -> kotlinx.coroutines.delay(millis) },
) : ManagedEngineCapabilities(),
    EngineReadinessRepository,
    AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val mirrorPublication = AtomicReference<LanMirrorPublication>()
    private val activationMutex = Mutex()
    private val adapterLease = ReentrantReadWriteLock()
    private val _mount = MutableStateFlow(WorkspaceMount.Opening)
    private val activationGeneration = AtomicLong(0)

    // Installation capabilities (including LAN) also exist on the bootstrap adapter, before a workspace is selected.
    private val installationCounter = AtomicLong(0)
    private val _installedGeneration = MutableStateFlow<Long?>(null)
    internal val installedGeneration: StateFlow<Long?> = _installedGeneration.asStateFlow()
    internal val previewCache: DataMemoPreviewCache = DataMemoPreviewCache(session = this, readiness = this)
    private val candidatePreparer = WorkspaceCandidatePreparer(candidateOpen, capabilityRegistry)

    // behavior-contract: stateful-var-ok: this is process-owned resource/lease/job handle, not a query cache
    private var activeAdapter: RustEngineAdapter? = null

    // behavior-contract: stateful-var-ok: this is process-owned resource/lease/job handle, not a query cache
    private var activeCapabilityToken: String? = null

    // behavior-contract: stateful-var-ok: this is process-owned resource/lease/job handle, not a query cache
    private var mirrorJob: kotlinx.coroutines.Job? = null

    /**
     * When non-null, session readiness is held by recovery authority and adapter mirrors must not
     * overwrite it with bootstrap Awaiting/Opening. Cleared only by a successful Ready install.
     */
    private val recoveryAuthority = AtomicReference<EngineReadiness.ReadOnlyRecovery?>(null)
    private val holdRecoveryAuthority: (EngineReadiness.ReadOnlyRecovery) -> Unit = { recovery ->
        recoveryAuthority.set(recovery)
        _mount.value = WorkspaceMount.Opening.copy(readiness = recovery, location = _mount.value.location)
    }

    private val engineStartRequested = AtomicBoolean(false)

    /**
     * Explicit engine start: idempotent across repeated requests and no-op for projection-only
     * processes, so a transient caller (tile, widget, recording state read) can never mount the
     * vault merely by resolving the graph.
     */
    override suspend fun requestEngineStart(): EngineReadiness {
        check(!closed.get()) { "Managed engine session is closed" }
        if (!ownsNativeEngine.ownsNativeEngine) {
            return readiness.value
        }
        if (engineStartRequested.compareAndSet(false, true)) {
            appScope.launch(engineDispatcher) { startOwnedEngine() }
        }
        return mount.first { it.readiness !is EngineReadiness.Opening }.readiness
    }

    override val mount: StateFlow<WorkspaceMount> = _mount.asStateFlow()
    override val readiness: StateFlow<EngineReadiness> =
        ProjectedStateFlow(_mount, WorkspaceMount::readiness)
    override val activeWorkspaceLocation: StateFlow<StorageLocation?> =
        ProjectedStateFlow(_mount, WorkspaceMount::location)
    override val workspaceAuthority: StateFlow<WorkspaceAuthority?> =
        ProjectedStateFlow(_mount, WorkspaceMount::authority)
    override val projectionFreshness: StateFlow<ProjectionFreshness> =
        ProjectedStateFlow(_mount, WorkspaceMount::freshness)

    override suspend fun loadMemoPreviews(
        requests: List<com.lomo.domain.model.MemoPreviewRenderRequest>,
    ): Map<String, com.lomo.domain.model.markdown.MarkdownRenderDocument> = previewCache.loadPreviews(requests)

    override suspend fun resnapshot() {
        check(!closed.get()) { "Managed engine session is closed" }
        // The read lease queues behind a retiring writer for the whole workspace close, and the
        // native state read may drive an opening job; neither may run on the caller (Main) thread.
        withContext(engineDispatcher) {
            // Recovery authority is session-owned; do not let bootstrap overwrite it.
            if (recoveryAuthority.get() != null) return@withContext
            adapterLease.read {
                activeAdapter?.resnapshot()
            }
        }
    }

    override suspend fun createRecoveryDiagnosticReport(): RecoveryDiagnosticReport {
        check(!closed.get()) { "Managed engine session is closed" }
        val recovery =
            _mount.value.readiness as? EngineReadiness.ReadOnlyRecovery
                ?: error("Recovery diagnostic export requires ReadOnlyRecovery")
        val location = _mount.value.location ?: directorySettingsRepository.currentRootLocation()
        val workspaceKind =
            when {
                location == null -> RecoveryWorkspaceKind.NONE
                isContentStorageUri(location.raw) -> RecoveryWorkspaceKind.SAF
                else -> RecoveryWorkspaceKind.DIRECT
            }
        return recovery.toDiagnosticReport(workspaceKind)
    }

    override suspend fun rebuildDerivedIndex(): DerivedIndexRebuildSummary {
        check(!closed.get()) { "Managed engine session is closed" }
        check(ownsNativeEngine.ownsNativeEngine) { "Projection-only process must not open a workspace engine" }
        engineStartRequested.set(true)
        return withContext(engineDispatcher) {
            activationMutex.withLock {
                val recovery =
                    _mount.value.readiness as? EngineReadiness.ReadOnlyRecovery
                        ?: error("Derived-index rebuild requires ReadOnlyRecovery")
                require(recovery.canRebuildDerivedIndex()) {
                    "Recovery ${recovery.code} is not a rebuildable SQLite failure"
                }
                val location =
                    checkNotNull(directorySettingsRepository.currentRootLocation()) {
                        "Derived-index rebuild requires a selected workspace"
                    }

                retireWorkspaceForReopen(location)

                try {
                    val rebuild =
                        candidatePreparer.rebuildProjectionForRecovery(
                            mediaRoots = directorySettingsRepository.mediaRootsFor(null),
                            location = location,
                            batchSize = RECOVERY_REBUILD_BATCH_SIZE,
                        )

                    // Reopen from the repaired projection and promote only a fully Ready candidate. The
                    // previous bootstrap/recovery owner remains non-writable until this atomic install.
                    val prepared = candidatePreparer.prepare(
                        location,
                        directorySettingsRepository.mediaRootsFor(null),
                    )
                    promoteCandidate(candidate = prepared, location = location)
                    DerivedIndexRebuildSummary(
                        memosIndexed = rebuild.memosIndexed,
                        fileCount = rebuild.fileCount,
                        attachmentCount = rebuild.attachmentCount,
                        corruptLomoIsolated = rebuild.corruptLomoIsolated,
                        highWaterRevision = rebuild.highWaterRevision,
                    )
                } catch (failure: Exception) {
                    holdRecoveryAuthority(recoveryFromThrowable(failure))
                    throw failure
                }
            }
        }
    }

    override suspend fun activateWorkspace(location: StorageLocation, mediaChange: MediaDirectoryChange?) {
        check(!closed.get()) { "Managed engine session is closed" }
        check(ownsNativeEngine.ownsNativeEngine) { "Projection-only process must not open a workspace engine" }
        engineStartRequested.set(true)
        require(location.raw.isNotBlank()) { "Workspace location must be non-blank" }
        withContext(engineDispatcher) {
            activationMutex.withLock {
                check(!closed.get()) { "Managed engine session is closed" }
                val current = _mount.value
                if (mediaChange == null && current.location == location &&
                    current.freshness is ProjectionFreshness.Retained
                ) {
                    val adapter = adapterLease.read { checkNotNull(activeAdapter) }
                    revalidateRetainedProjection(adapter, checkNotNull(current.authority))
                    return@withLock
                }
                val previousVerified = WorkspaceMountTransitions.verifiedOrNull(_mount.value)
                val reopening = retireWorkspaceForReopen(location)
                val firstSelection = current.readiness is EngineReadiness.AwaitingWorkspaceSelection
                if (firstSelection) {
                    _mount.value = WorkspaceMount.Opening
                } else if (!reopening) {
                    WorkspaceMountTransitions.revalidating(previousVerified)?.let { _mount.value = it }
                }
                try {
                    val prepared = candidatePreparer.prepare(
                        location,
                        directorySettingsRepository.mediaRootsFor(mediaChange),
                        allowRetainedProjection = mediaChange != null,
                    )
                    promoteWorkspace(prepared, location)
                } catch (failure: Exception) {
                    if (firstSelection && _mount.value == WorkspaceMount.Opening) {
                        _mount.value = current
                    } else if (reopening) {
                        holdRecoveryAuthority(recoveryFromThrowable(failure))
                    } else {
                        WorkspaceMountTransitions.restoreVerified(_mount.value, previousVerified)
                            ?.let { _mount.value = it }
                    }
                    throw failure
                }
            }
        }
    }

    /** A second native owner cannot acquire the same workspace's process lock. */
    private fun retireWorkspaceForReopen(location: StorageLocation): Boolean {
        val identity = storageDirectoryIdentity(location.raw)
        val retirement = adapterLease.write {
            val previous = activeAdapter ?: return@write null
            val token = activeCapabilityToken ?: return@write null
            if (capabilityRegistry.resolve(token).stableWorkspaceId != identity) return@write null
            detachActiveAdapterLocked()
            _mount.value = WorkspaceMount.Opening.copy(location = location)
            AdapterRetirement(token, runCatching(previous::close).exceptionOrNull())
        } ?: return false
        retirement.previousToken?.let(capabilityRegistry::revoke)
        retirement.failure?.let { failure ->
            holdRecoveryAuthority(recoveryFromThrowable(failure))
            throw failure
        }
        return true
    }

    private suspend fun startOwnedEngine() = activationMutex.withLock {
        if (closed.get() || recoveryAuthority.get() != null || _mount.value.authority != null) {
            return@withLock
        }
        candidatePreparer.restore(
            directories = directorySettingsRepository,
            retryDelay = retryDelayMillis,
            canRetry = { !closed.get() },
            onRecovery = holdRecoveryAuthority,
            install = ::promoteWorkspace,
        )
        if (!closed.get() && recoveryAuthority.get() == null && activeAdapter == null) {
            installBootstrapLocked()
        }
    }

    /** Queue any retained projection's revalidation behind the current activation. */
    private fun promoteWorkspace(prepared: ManagedWorkspaceCandidate, location: StorageLocation) {
        val authority = promoteCandidate(candidate = prepared, location = location)
        if (!prepared.projectionVerified && authority != null) {
            appScope.launch(engineDispatcher) {
                activationMutex.withLock { revalidateRetainedProjection(prepared.adapter, authority) }
            }
        }
    }

    /** The activation mutex keeps the same installed adapter throughout retry. */
    private suspend fun revalidateRetainedProjection(adapter: RustEngineAdapter, authority: WorkspaceAuthority) {
        if (adapterLease.read { activeAdapter !== adapter } || closed.get()) return
        val isSaf = _mount.value.location?.let { isContentStorageUri(it.raw) } == true
        val result =
            try {
                retryColdStartSaf(
                    isSaf = isSaf,
                    retryDelay = retryDelayMillis,
                    canRetry = { !closed.get() && adapterLease.read { activeAdapter === adapter } },
                ) {
                    adapterLease.read {
                        if (closed.get() || activeAdapter !== adapter) {
                            null
                        } else {
                            adapter.startRebuild(RECOVERY_REBUILD_BATCH_SIZE)
                        }
                    }
                } ?: return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                adapterLease.write {
                    if (!closed.get() && activeAdapter === adapter) {
                        val stageRecovery =
                            recoveryFromThrowable(failure)
                                .copy(workspaceStage = com.lomo.domain.model.WorkspaceFailureStage.INDEX)
                        recoveryAuthority.set(stageRecovery)
                        _mount.value = _mount.value.copy(
                            readiness = stageRecovery,
                            freshness = ProjectionFreshness.Retained(authority.projectionRevision),
                        )
                    }
                }
                return
            }
        adapterLease.write {
            if (!closed.get() && activeAdapter === adapter) {
                invalidation.reanchorProjection(result.highWaterRevision.toStoreLong("projection_revision"))
                recoveryAuthority.set(null)
                _mount.value = _mount.value.copy(
                    readiness = EngineReadiness.Ready,
                    authority = authority.copy(projectionRevision = result.highWaterRevision),
                    freshness = ProjectionFreshness.Verified(result.highWaterRevision),
                )
            }
        }
    }

    private fun installBootstrapLocked() {
        runCatching { candidatePreparer.openBootstrap() }
            .onSuccess { candidate ->
                adapterLease.write {
                    if (closed.get() || recoveryAuthority.get() != null || activeAdapter != null) {
                        releaseCandidate(
                            candidate.adapter,
                            candidate.capabilityToken,
                            IllegalStateException("Bootstrap engine was superseded before install"),
                            capabilityRegistry,
                        )
                        return@write
                    }
                    installAdapterLocked(
                        candidate.adapter,
                        candidate.capabilityToken,
                        WorkspaceMount.Opening.copy(readiness = candidate.adapter.readiness.value),
                    )
                }
            }
            .onFailure { error -> holdRecoveryAuthority(recoveryFromThrowable(error)) }
    }

    override suspend fun clearWorkspace() {
        if (closed.get()) return
        check(ownsNativeEngine.ownsNativeEngine) { "Projection-only process must not open a workspace engine" }
        engineStartRequested.set(true)
        withContext(engineDispatcher) {
            activationMutex.withLock {
                if (closed.get()) return@withContext
                // Reselect / failed first selection: open awaiting engine under the activation mutex.
                promoteCandidate(candidate = candidatePreparer.openBootstrap(), location = null)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val retirement =
            adapterLease.write {
                val token = activeCapabilityToken
                val adapter = activeAdapter
                detachActiveAdapterLocked()
                recoveryAuthority.set(null)
                _mount.value = WorkspaceMount.Opening.copy(readiness = EngineReadiness.ShuttingDown)
                AdapterRetirement(
                    previousToken = token,
                    failure = adapter?.let { runCatching(it::close).exceptionOrNull() },
                )
            }
        // A failing engine close must not skip capability revoke or the terminal readiness value.
        retirement.previousToken?.let(capabilityRegistry::revoke)
        retirement.failure?.let { throw it }
    }

    override fun rebuildActiveStore(batchSize: UInt): com.lomo.nativebridge.StoreRebuildResult =
        withActiveWorkspaceAdapter { adapter -> adapter.startRebuild(batchSize) }

    /**
     * RetiringPrevious → Committed: the outgoing owner is released first and only a complete
     * retirement publishes [candidate] as the committed authority.
     */
    private fun promoteCandidate(
        candidate: ManagedWorkspaceCandidate,
        location: StorageLocation?,
    ): WorkspaceAuthority? {
        val promotion =
            try {
                retirePreviousAndCommit(
                    candidate,
                    location,
                )
            } catch (failure: Exception) {
                // Commitment validation can throw before the adapter lease mutates. Release
                // the candidate unless it already became the active owner, so its native
                // handle and capability token cannot leak with the workspace unprepared.
                if (adapterLease.read { activeAdapter !== candidate.adapter }) {
                    releaseCandidate(
                        candidate.adapter,
                        candidate.capabilityToken,
                        failure,
                        capabilityRegistry,
                    )
                }
                throw failure
            }
        return when (promotion) {
            is AdapterPromotion.Committed -> {
                promotion.previousToken
                    ?.takeIf { it != candidate.capabilityToken }
                    ?.let(capabilityRegistry::revoke)
                promotion.authority
            }

            is AdapterPromotion.CandidateRejected -> {
                rejectWorkspaceCandidate(
                    candidate,
                    promotion.recovery.toActivationFailure(),
                    capabilityRegistry,
                )
            }

            is AdapterPromotion.RetirementFailed -> {
                val failure = promotion.failure
                // The previous owner could not be retired, so two writers could otherwise hold the
                // same workspace. Publish neither and freeze the session in structured recovery.
                promotion.previousToken
                    ?.takeIf { it != candidate.capabilityToken }
                    ?.let(capabilityRegistry::revoke)
                holdRecoveryAuthority(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.INTERNAL,
                        code = "workspace_retire_failed",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = failure.message ?: "Previous workspace engine could not be retired",
                    ),
                )
                rejectWorkspaceCandidate(candidate, failure, capabilityRegistry)
            }
        }
    }

    private fun retirePreviousAndCommit(
        candidate: ManagedWorkspaceCandidate,
        location: StorageLocation?,
    ): AdapterPromotion = adapterLease.write {
        candidate.adapter.withReadinessAtCommit { candidateReadiness ->
            if (candidate.workspaceId != null && candidateReadiness !is EngineReadiness.Ready) {
                return@withReadinessAtCommit AdapterPromotion.CandidateRejected(
                    workspaceOpenRecovery(candidateReadiness),
                )
            }
            // Commitment validation precedes adapter mutation: mint the generation and
            // re-anchor the publication clock while the outgoing owner still holds the
            // lease. A rejected reanchor then leaves the previous adapter installed and
            // its mount authoritative instead of a candidate with no published authority.
            val authority =
                candidate.workspaceId?.let { id ->
                    WorkspaceAuthority(
                        workspaceId = id,
                        generation = activationGeneration.incrementAndGet(),
                        projectionRevision = checkNotNull(candidate.projectionRevision),
                    )
                }
            if (authority != null) {
                invalidation.reanchor(
                    generation = authority.generation,
                    highWaterRevision = authority.projectionRevision.toStoreLong("projection_revision"),
                )
            }
            val token = activeCapabilityToken
            val previous = activeAdapter
            detachActiveAdapterLocked()
            // Exclusive lease waits for every in-flight workspace call before close.
            val failure = previous?.let { runCatching(it::close).exceptionOrNull() }
            if (failure != null) {
                return@withReadinessAtCommit AdapterPromotion.RetirementFailed(token, failure)
            }
            // Ready install clears any prior recovery authority and becomes sole publisher.
            recoveryAuthority.set(null)
            installAdapterLocked(
                candidate.adapter,
                candidate.capabilityToken,
                WorkspaceMount(
                    readiness = candidateReadiness,
                    location = location,
                    authority = authority,
                    attachments = candidate.configuredAttachments,
                    freshness =
                    if (authority == null) {
                        ProjectionFreshness.Unavailable
                    } else {
                        if (candidate.projectionVerified) {
                            ProjectionFreshness.Verified(checkNotNull(candidate.projectionRevision))
                        } else {
                            ProjectionFreshness.Revalidating(checkNotNull(candidate.projectionRevision))
                        }
                    },
                ),
                manualAttachments = candidate.manualAttachments,
            )
            AdapterPromotion.Committed(token, authority)
        }
    }

    private val configuredManualAttachments = AtomicReference(
        com.lomo.domain.model.WorkspaceAttachmentDirectories(),
    )

    private fun installAdapterLocked(
        adapter: RustEngineAdapter,
        capabilityToken: String?,
        mount: WorkspaceMount,
        manualAttachments: com.lomo.domain.model.WorkspaceAttachmentDirectories =
            com.lomo.domain.model.WorkspaceAttachmentDirectories(),
    ) {
        mirrorJob?.cancel()
        activeAdapter = adapter
        activeCapabilityToken = capabilityToken
        configuredManualAttachments.set(manualAttachments)
        _mount.value = mount
        _installedGeneration.value = installationCounter.incrementAndGet()
        mirrorJob =
            appScope.launch {
                adapter.readiness.collect { value ->
                    adapterLease.read {
                        if (!closed.get() && activeAdapter === adapter && recoveryAuthority.get() == null) {
                            if (value is EngineReadiness.Ready) {
                                val current = _mount.value
                                if (current.authority != null) {
                                    _mount.value = current.copy(readiness = value)
                                }
                            } else {
                                _mount.value = WorkspaceMount.Opening.copy(
                                    readiness = value,
                                    location = _mount.value.location,
                                )
                            }
                        }
                    }
                }
            }
    }

    /** Drops the outgoing owner before it is closed, so no route can reach a retiring adapter. */
    private fun detachActiveAdapterLocked() {
        mirrorJob?.cancel()
        mirrorJob = null
        mirrorPublication.set(null)
        activeAdapter = null
        _installedGeneration.value = null
        activeCapabilityToken = null
    }

    protected override fun <T> withActiveWorkspaceAdapter(block: (RustEngineAdapter) -> T): T =
        withWorkspaceAdapter(WorkspaceMount::admitsProjectionWrites, block)

    override fun awaitLanInbox(lastGeneration: ULong, timeoutMs: ULong): LanInboxWait =
        super.awaitLanInbox(lastGeneration, timeoutMs).also { observed ->
            val publication = observed.inbox?.mirrorPublication
            if (publication != null && !closed.get() && mirrorPublication.getAndSet(publication) != publication) {
                invalidation.reanchorProjection(publication.revision.toStoreLong("projection_revision"))
            }
        }

    override fun importArchiveFolder(
        folder: com.lomo.nativebridge.ArchiveFolderHost,
    ): com.lomo.nativebridge.StoreRebuildResult = super.importArchiveFolder(folder).also { rebuilt ->
        invalidation.reanchorProjection(rebuilt.highWaterRevision.toStoreLong("projection_revision"))
    }

    override fun chooseInitialLayout(sharded: Boolean) = withActiveWorkspaceAdapter {
        it.chooseInitialLayout(sharded)
        publishLayoutMode(sharded)
    }

    override fun workspaceLayoutMigrationProgress(): com.lomo.nativebridge.WorkspaceLayoutMigrationProgressDto? {
        if (closed.get()) return null
        return adapterLease.read {
            activeAdapter?.takeIf { _mount.value.admitsProjectionReads }?.workspaceLayoutMigrationProgress()
        }
    }

    private fun publishLayoutMode(sharded: Boolean) {
        val current = mount.value
        val root = checkNotNull(current.location)
        capabilityRegistry.setYearlyLayout(checkNotNull(activeCapabilityToken), yearly = sharded)
        val nextAttachments = if (sharded) {
            com.lomo.domain.model.WorkspaceAttachmentDirectories(root, root, yearly = true)
        } else {
            configuredManualAttachments.get()
        }
        _mount.value = current.copy(attachments = nextAttachments)
    }

    override fun migrateWorkspaceLayout(availableBytes: (StorageLocation) -> ULong?): ULong =
        withActiveWorkspaceAdapter {
            val location = checkNotNull(mount.value.location) { "Workspace location is unavailable" }
            capabilityRegistry.withYearlyDestinations(checkNotNull(activeCapabilityToken)) {
                it.migrateWorkspaceLayout(availableBytes(location))
            }.also { revision ->
                publishLayoutMode(sharded = true)
                invalidation.reanchorProjection(revision.toStoreLong("projection_revision"))
            }
        }

    protected override fun <T> withProjectionAdapter(block: (RustEngineAdapter) -> T): T =
        withWorkspaceAdapter(WorkspaceMount::admitsProjectionReads, block)

    private fun <T> withWorkspaceAdapter(admits: (WorkspaceMount) -> Boolean, block: (RustEngineAdapter) -> T): T {
        check(!closed.get()) { "Managed engine session is closed" }
        return adapterLease.read {
            check(admits(_mount.value)) {
                "Workspace projection does not permit this operation"
            }
            val adapter = activeAdapter ?: error("Managed engine session has no active adapter")
            block(adapter)
        }
    }

    /**
     * Installation-level capabilities remain available on the bootstrap Awaiting engine.
     * Capture the owner under the routing lock, then let its native-handle lease protect
     * the call. A long-lived LAN observation must not pin the workspace routing lock:
     * retirement needs to reach port.close(), which wakes that observation before draining it.
     * Workspace-scoped calls retain their routing lease through completion above.
     */
    protected override fun <T> withActiveEngineAdapter(block: (RustEngineAdapter) -> T): T {
        check(!closed.get()) { "Managed engine session is closed" }
        val adapter = adapterLease.read {
            check(!closed.get()) { "Managed engine session is closed" }
            activeAdapter ?: error("Managed engine session has no active adapter")
        }
        return block(adapter)
    }

    protected override fun <T> withInstalledEngineAdapter(unhosted: () -> T, block: (RustEngineAdapter) -> T): T {
        check(!closed.get()) { "Managed engine session is closed" }
        return when (val adapter = adapterLease.read { activeAdapter }) {
            null -> unhosted()
            else -> block(adapter)
        }
    }

    private sealed interface AdapterPromotion {
        data class Committed(val previousToken: String?, val authority: WorkspaceAuthority?) : AdapterPromotion

        data class CandidateRejected(val recovery: EngineReadiness.ReadOnlyRecovery) : AdapterPromotion

        data class RetirementFailed(val previousToken: String?, val failure: Throwable) : AdapterPromotion
    }

    /** Outcome of releasing the outgoing workspace owner during process close. */
    private data class AdapterRetirement(val previousToken: String?, val failure: Throwable?)

    companion object {
        private const val RECOVERY_REBUILD_BATCH_SIZE: UInt = 64u
    }
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class ProjectedStateFlow<S, T>(private val source: StateFlow<S>, private val project: (S) -> T) :
    StateFlow<T> {
    override val value: T
        get() = project(source.value)

    override val replayCache: List<T>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        var hasEmitted = false
        var lastValue: Any? = null
        source.collect { state ->
            val projected = project(state)
            if (!hasEmitted || projected != lastValue) {
                hasEmitted = true
                lastValue = projected
                collector.emit(projected)
            }
        }
    }
}
