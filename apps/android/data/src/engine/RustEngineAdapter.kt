package com.lomo.data.engine

import com.lomo.data.engine.archive.ArchiveNativeBridge
import com.lomo.data.engine.lan.LanChunkSend
import com.lomo.data.engine.lan.LanDeviceIdentity
import com.lomo.data.engine.lan.LanDiscoveredPeer
import com.lomo.data.engine.lan.LanDiscoveryFacts
import com.lomo.data.engine.lan.LanInboxWait
import com.lomo.data.engine.lan.LanLocalIdentity
import com.lomo.data.engine.lan.LanNetworkFacts
import com.lomo.data.engine.lan.LanPairingChallenge
import com.lomo.data.engine.lan.LanPeerPage
import com.lomo.data.engine.lan.LanProtocolLimits
import com.lomo.data.engine.lan.LanSendItemPlan
import com.lomo.data.engine.lan.LanServiceState
import com.lomo.data.engine.lan.LanSessionChallenge
import com.lomo.data.engine.lan.LanTransferShape
import com.lomo.data.engine.media.MediaNativeBridge
import com.lomo.data.engine.store.StoreNativeBridge
import com.lomo.data.engine.store.toStoreCommit
import com.lomo.data.repository.StoreInvalidationBus
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Adapts one native engine handle into domain readiness.
 *
 * Constructed only through [acquire], which owns the native port for the whole fallible acquisition
 * so a caller either receives a fully-owned adapter or nothing at all.
 *
 * Not the process owner — [ManagedEngineSession] opens/closes adapters and is the sole
 * [com.lomo.domain.repository.EngineReadinessRepository].
 */
internal class RustEngineAdapter private constructor(
    private val native: WorkspaceNativeEnginePort,
    private val platformBatchRunner: PlatformBatchRunner,
    private val invalidation: StoreInvalidationBus,
    sessionOpenResult: com.lomo.nativebridge.SessionOpenResult?,
) : WorkspaceNativeAdapter,
    WorkspaceLibraryBridge,
    WorkspaceLayoutAccess,
    WorkspaceTextPort by native,
    StoreNativeBridge by native,
    MediaNativeBridge by native,
    ArchiveNativeBridge by native,
    WorkspaceMediaSyncBridge by native,
    SessionNativeBridge by native,
    AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val _readiness = MutableStateFlow<EngineReadiness>(EngineReadiness.Opening)

    /** The in-band readable revision and whether this open has already revalidated it. */
    val sessionProjectionRevision: ULong? = sessionOpenResult?.projectionRevision
    val sessionProjectionVerified: Boolean = sessionOpenResult?.projectionVerified == true

    val readiness: StateFlow<EngineReadiness> = _readiness.asStateFlow()

    /**
     * Holds the adapter's snapshot lock while a session decides whether to publish this adapter.
     * Native invalidations use the same lock, so Ready validation and authority publication form
     * one boundary transaction instead of a check-then-commit race.
     */
    @Synchronized
    fun <T> withReadinessAtCommit(block: (EngineReadiness) -> T): T = block(_readiness.value)

    @Synchronized
    fun resnapshot() {
        check(!closed.get()) { "Rust engine adapter is closed" }
        _readiness.value = runCatching(::readReadiness).getOrElse(::boundaryRecovery)
    }

    override fun lanTransferShape(): LanTransferShape = withEngineFailureConversion { native.lanTransferShape() }

    override fun armWorkspaceMirror(peerId: String) = withEngineFailureConversion { native.armWorkspaceMirror(peerId) }

    override fun sendWorkspaceMirror(sessionId: String) =
        withEngineFailureConversion { native.sendWorkspaceMirror(sessionId) }

    override fun cancelWorkspaceMirrorReceive() = withEngineFailureConversion { native.cancelWorkspaceMirrorReceive() }

    override fun lanProtocolLimits(): LanProtocolLimits = withEngineFailureConversion { native.lanProtocolLimits() }

    override fun updateLanNetworkSnapshot(snapshot: LanNetworkFacts) {
        withEngineFailureConversion { native.updateLanNetworkSnapshot(snapshot) }
    }

    override fun updateLanDiscoverySnapshot(snapshot: LanDiscoveryFacts) {
        withEngineFailureConversion { native.updateLanDiscoverySnapshot(snapshot) }
    }

    override fun startLanService(): LanServiceState = withEngineFailureConversion { native.startLanService() }

    override fun stopLanService(): LanServiceState = withEngineFailureConversion { native.stopLanService() }

    override fun listLanDiscoveredPeers(): List<LanDiscoveredPeer> =
        withEngineFailureConversion { native.listLanDiscoveredPeers() }

    override fun configureLanIdentity(identity: LanDeviceIdentity): LanLocalIdentity =
        withEngineFailureConversion { native.configureLanIdentity(identity) }

    override fun beginLanPairing(peerDeviceId: String, nowMs: Long, ttlMs: Long): LanPairingChallenge =
        withEngineFailureConversion { native.beginLanPairing(peerDeviceId, nowMs, ttlMs) }

    override fun awaitLanInbox(lastGeneration: ULong, timeoutMs: ULong): LanInboxWait =
        withEngineFailureConversion { native.awaitLanInbox(lastGeneration, timeoutMs) }

    override fun confirmLanPairing(pairingId: String, signature: ByteArray, nowMs: Long) {
        withEngineFailureConversion { native.confirmLanPairing(pairingId, signature, nowMs) }
    }

    override fun declineLanPairing(pairingId: String) {
        withEngineFailureConversion { native.declineLanPairing(pairingId) }
    }

    override fun beginLanSession(peerDeviceId: String, nowMs: Long, ttlMs: Long): LanSessionChallenge =
        withEngineFailureConversion { native.beginLanSession(peerDeviceId, nowMs, ttlMs) }

    override fun confirmLanSession(sessionId: String, signature: ByteArray, nowMs: Long) {
        withEngineFailureConversion { native.confirmLanSession(sessionId, signature, nowMs) }
    }

    override fun prepareLanBatch(sessionId: String, batchId: String, items: List<LanSendItemPlan>) {
        withEngineFailureConversion { native.prepareLanBatch(sessionId, batchId, items) }
    }

    override fun approveLanBatch(sessionId: String, batchId: String, nowMs: Long, ttlMs: Long) {
        withEngineFailureConversion { native.approveLanBatch(sessionId, batchId, nowMs, ttlMs) }
    }

    override fun rejectLanBatch(sessionId: String, batchId: String, rejectedAtMs: Long) {
        withEngineFailureConversion { native.rejectLanBatch(sessionId, batchId, rejectedAtMs) }
    }

    override fun sendLanBatchChunks(chunks: List<LanChunkSend>) {
        withEngineFailureConversion { native.sendLanBatchChunks(chunks) }
    }

    override fun lanUnconfirmedBatchChunks(batchId: String, itemIndex: UInt, attachmentSlot: UInt): List<UInt> =
        withEngineFailureConversion {
            native.lanUnconfirmedBatchChunks(batchId, itemIndex, attachmentSlot)
        }

    override fun commitReceivedLanItem(
        batchId: String,
        itemIndex: UInt,
        nowMs: Long,
    ): com.lomo.nativebridge.StoreMemoCommit {
        val commit =
            withEngineFailureConversion {
                native.commitReceivedLanItem(batchId, itemIndex, nowMs)
            }
        invalidation.publish(commit.toStoreCommit())
        return commit
    }

    override fun failReceivedLanItem(batchId: String, itemIndex: UInt, code: String) =
        withEngineFailureConversion { native.failReceivedLanItem(batchId, itemIndex, code) }

    override fun listLanPeers(): LanPeerPage = withEngineFailureConversion { native.listLanPeers() }

    override fun revokeLanPeer(deviceId: String, revokedAtMs: Long): LanPeerPage =
        withEngineFailureConversion { native.revokeLanPeer(deviceId, revokedAtMs) }

    override fun renderMarkdown(content: String, schemaVersion: UInt) = native.renderMarkdown(content, schemaVersion)

    override fun sessionToggleTask(
        request: com.lomo.nativebridge.SessionToggleTaskRequest,
    ): com.lomo.nativebridge.StoreMemoCommit {
        val commit = native.sessionToggleTask(request)
        invalidation.publish(commit.toStoreCommit())
        return commit
    }

    override fun startRebuild(batchSize: UInt): com.lomo.nativebridge.StoreRebuildResult = withEngineFailureConversion(
        com.lomo.domain.model.WorkspaceFailureStage.INDEX,
    ) { native.startRebuild(batchSize) }

    override fun imagePreview(
        sourceKey: String,
        sourcePath: String,
        grid: Boolean,
    ): com.lomo.nativebridge.ImagePreviewDto =
        withEngineFailureConversion(com.lomo.domain.model.WorkspaceFailureStage.INDEX) {
            native.imagePreview(sourceKey, sourcePath, grid)
        }

    override fun imagePreviewFromDescriptor(
        sourceKey: String,
        descriptor: com.lomo.nativebridge.ImagePreviewDescriptor,
        grid: Boolean,
    ): com.lomo.nativebridge.ImagePreviewDto =
        withEngineFailureConversion(com.lomo.domain.model.WorkspaceFailureStage.INDEX) {
            native.imagePreviewFromDescriptor(sourceKey, descriptor, grid)
        }

    override fun sessionMediaOrphanSweep(
        nowMs: ULong?,
        recoveryWindowMs: ULong,
        externalDrafts: List<com.lomo.nativebridge.SessionDraftGuardDto>,
    ): com.lomo.nativebridge.SessionMediaSweepReportDto = withEngineFailureConversion {
        native.sessionMediaOrphanSweep(nowMs, recoveryWindowMs, externalDrafts)
    }

    override fun exportArchiveFolder(
        folder: com.lomo.nativebridge.ArchiveFolderHost,
        mediaCapabilities: List<String>,
        sealedYears: List<UShort>,
        compressText: Boolean,
    ): ULong = withEngineFailureConversion {
        native.exportArchiveFolder(folder, mediaCapabilities, sealedYears, compressText)
    }

    override fun importArchiveFolder(
        folder: com.lomo.nativebridge.ArchiveFolderHost,
    ): com.lomo.nativebridge.StoreRebuildResult = withEngineFailureConversion { native.importArchiveFolder(folder) }

    fun usesYearlyFolders(): Boolean = withEngineFailureConversion { native.usesYearlyFolders() }

    override fun workspacePhysicalLayout(): com.lomo.nativebridge.WorkspacePhysicalLayoutDto =
        withEngineFailureConversion { native.workspacePhysicalLayout() }

    override fun chooseInitialLayout(sharded: Boolean) =
        withEngineFailureConversion { native.chooseInitialLayout(sharded) }

    override fun workspaceLayoutMigrationProgress(): com.lomo.nativebridge.WorkspaceLayoutMigrationProgressDto =
        withEngineFailureConversion { native.workspaceLayoutMigrationProgress() }

    fun migrateWorkspaceLayout(availableBytes: ULong?): ULong =
        withEngineFailureConversion { native.migrateWorkspaceLayout(availableBytes) }

    /** Before publication the adapter is private. Subsequent refreshes hold the snapshot lock. */
    private fun readReadiness(): EngineReadiness {
        val state = native.state()
        if (state !is NativeEngineSnapshot.Opening) return state.toDomain()
        return when (val terminal = platformBatchRunner.drive(state.jobId)) {
            is NativeJobStep.Failed -> NativeEngineSnapshot.ReadOnlyRecovery(terminal.failure).toDomain()
            is NativeJobStep.BlockedByConflict -> NativeEngineSnapshot.ReadOnlyRecovery(terminal.failure).toDomain()
            else -> native.state().toDomain()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) native.close()
    }

    companion object {
        /** Own the native handle from the first snapshot, including a failing bootstrap. */
        fun acquire(
            native: WorkspaceNativeEnginePort,
            platformBatchRunner: PlatformBatchRunner,
            invalidation: StoreInvalidationBus,
            sessionOpenResult: com.lomo.nativebridge.SessionOpenResult?,
        ): RustEngineAdapter = runCatching {
            RustEngineAdapter(native, platformBatchRunner, invalidation, sessionOpenResult).apply {
                _readiness.value = readReadiness()
            }
        }.getOrElse { failure ->
            runCatching(native::close).exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}

private fun NativeEngineSnapshot.toDomain(): EngineReadiness = when (this) {
    NativeEngineSnapshot.AwaitingWorkspaceSelection -> EngineReadiness.AwaitingWorkspaceSelection

    is NativeEngineSnapshot.Opening -> EngineReadiness.Opening

    is NativeEngineSnapshot.Ready -> EngineReadiness.Ready

    is NativeEngineSnapshot.ReadOnlyRecovery ->
        EngineReadiness.ReadOnlyRecovery(
            category = failure.category.toFailureCategory(),
            code = failure.code,
            retryDisposition = failure.retryDisposition.toRetryDisposition(),
            diagnostic = failure.diagnostic,
        )

    NativeEngineSnapshot.ShuttingDown -> EngineReadiness.ShuttingDown
}

internal fun String.toFailureCategory(): EngineFailureCategory = EngineFailureCategory.fromWireOrNull(this)
    ?: error("Unknown Rust engine failure category: $this")

private fun String.toRetryDisposition(): EngineRetryDisposition = EngineRetryDisposition.fromWireOrNull(this)
    ?: error("Unknown Rust engine retry disposition: $this")

private fun boundaryRecovery(error: Throwable): EngineReadiness.ReadOnlyRecovery = EngineReadiness.ReadOnlyRecovery(
    category = EngineFailureCategory.INTERNAL,
    code = "engine_state_unavailable",
    retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
    diagnostic =
    "Rust engine state could not be read at the adapter boundary: " +
        (error.message ?: error::class.qualifiedName ?: "unknown failure"),
)
