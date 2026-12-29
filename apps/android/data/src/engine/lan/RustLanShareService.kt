package com.lomo.data.engine.lan

import android.content.Context
import android.os.Build
import androidx.core.net.toUri
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.measureSha256
import com.lomo.data.engine.sha256Hex
import com.lomo.data.engine.toHexLower
import com.lomo.data.local.datastore.LomoLanSharePreferencesStore
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.LanBatchDecision
import com.lomo.domain.model.LanIncomingBatch
import com.lomo.domain.model.LanPairingRequest
import com.lomo.domain.model.LanReceivedItemResult
import com.lomo.domain.model.LanShareRuntimeState
import com.lomo.domain.model.LanShareStartupFailure
import com.lomo.domain.model.LanTrustedPeer
import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.ShareTransferErrorPolicy
import com.lomo.domain.model.ShareTransferState
import com.lomo.domain.model.WorkspaceMirrorStatus
import com.lomo.domain.model.markdown.MarkdownAttachment
import com.lomo.domain.model.markdown.localAttachments
import com.lomo.domain.repository.LanShareService
import com.lomo.domain.repository.MediaSourceResolver
import com.lomo.domain.repository.WorkspaceMirrorService
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

private const val RANDOM_ID_BYTES = 16

/**
 * Sole production LAN adapter. Protocol and durable state stay in [ManagedEngineSession]; this
 * class only supplies Android byte streams, Keystore signatures, preferences and UI projections.
 */
internal class RustLanShareService(
    private val context: Context,
    private val preferences: LomoLanSharePreferencesStore,
    private val engine: ManagedEngineSession,
    private val media: MediaSourceResolver,
    private val runtime: LanRuntimeCoordinator,
    private val deviceKey: LanDeviceKey,
    private val appScope: CoroutineScope,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) : LanShareService,
    WorkspaceMirrorService {
    private val _incomingBatches = MutableStateFlow<List<LanIncomingBatch>>(emptyList())
    private val _trustedPeers = MutableStateFlow<List<LanTrustedPeer>>(emptyList())
    private val _transferState = MutableStateFlow<ShareTransferState>(ShareTransferState.Idle)
    private val _runtimeState = MutableStateFlow(LanShareRuntimeState.Stopped)
    private val _startupFailures = MutableSharedFlow<LanShareStartupFailure>(extraBufferCapacity = 1)
    private val mirrorCommand = Mutex()
    private val outgoingMirrorStatus = MutableStateFlow<WorkspaceMirrorStatus?>(null)
    private val outgoingPayloads = ConcurrentHashMap<String, OutgoingPayload>()
    private val transmitting = ConcurrentHashMap.newKeySet<String>()
    private val rebindingOutgoing = ConcurrentHashMap.newKeySet<String>()

    override val pendingPairing: StateFlow<LanPairingRequest?> = runtime.inbox
        .map { it.pairingChallenges.firstOrNull()?.toDomain() }
        .stateIn(appScope, SharingStarted.Eagerly, null)
    override val incomingBatches: StateFlow<List<LanIncomingBatch>> = _incomingBatches.asStateFlow()
    override val trustedPeers: StateFlow<List<LanTrustedPeer>> = _trustedPeers.asStateFlow()
    override val transferState: StateFlow<ShareTransferState> = _transferState.asStateFlow()
    override val lanShareRuntimeState: StateFlow<LanShareRuntimeState> = _runtimeState.asStateFlow()
    override val lanShareStartupFailures: Flow<LanShareStartupFailure> = _startupFailures.asSharedFlow()
    override val lanShareEnabled: Flow<Boolean> = preferences.lanShareEnabled
    override val lanShareDeviceName: StateFlow<String> =
        preferences.lanShareDeviceName
            .map(::resolvedDeviceName)
            .stateIn(appScope, SharingStarted.Eagerly, resolvedDeviceName(null))

    private val nearbyDevices =
        runtime.discoveredPeers
            .combine(_trustedPeers) { peers, trustedPeers ->
                val trustedIds = trustedPeers.mapTo(HashSet(), LanTrustedPeer::deviceId)
                peers.map { peer ->
                    DiscoveredDevice(
                        deviceId = peer.deviceId,
                        name = peer.displayName,
                        host = peer.host,
                        port = peer.port.toInt(),
                        trusted = peer.deviceId in trustedIds,
                    )
                }
            }

    @OptIn(ExperimentalCoroutinesApi::class)
    override val discoveredDevices: Flow<List<DiscoveredDevice>> =
        lanShareEnabled.distinctUntilChanged().flatMapLatest { enabled ->
            if (!enabled) {
                flowOf(emptyList())
            } else {
                nearbyDevices
                    .onStart {
                        val name = lanShareDeviceName.value
                        runtime.startServices(name)
                        refreshPeers()
                        runtime.startDiscovery(name)
                    }
                    .onCompletion { runtime.stopDiscovery() }
                    .catch { failure ->
                        if (failure !is Exception || failure is CancellationException) throw failure
                        Timber.w(failure, "LAN discovery failed")
                        _startupFailures.emit(LanShareStartupFailure.DiscoveryStartFailed)
                        emit(emptyList())
                    }
            }
        }.flowOn(dispatcherProvider.io)
            .stateIn(appScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), emptyList())

    override val workspaceMirrorStatus: StateFlow<WorkspaceMirrorStatus> =
        runtime.inbox
            .combine(outgoingMirrorStatus) { inbox, outgoing -> outgoing ?: inbox.workspaceMirror }
            .stateIn(appScope, SharingStarted.Eagerly, WorkspaceMirrorStatus.Idle)

    init {
        appScope.launch(dispatcherProvider.io) {
            runtime.inbox.collect(::publishInbox)
        }
        appScope.launch {
            runtime.serviceState.collect { service ->
                _runtimeState.value = if (service.phase == LanServicePhase.Listening) {
                    LanShareRuntimeState.Running
                } else {
                    LanShareRuntimeState.Stopped
                }
            }
        }
        appScope.launch {
            runtime.failure.collect { failure ->
                when (failure?.operation) {
                    LanRuntimeFailureOperation.Permission -> {
                        _runtimeState.value = LanShareRuntimeState.PermissionBlocked
                    }

                    LanRuntimeFailureOperation.Topology -> _runtimeState.value = LanShareRuntimeState.WaitingForTopology

                    LanRuntimeFailureOperation.Discovery ->
                        _startupFailures.emit(LanShareStartupFailure.DiscoveryStartFailed)

                    LanRuntimeFailureOperation.Network, LanRuntimeFailureOperation.ServiceFailed ->
                        _startupFailures.emit(LanShareStartupFailure.ServiceRegistrationFailed)

                    LanRuntimeFailureOperation.ConnectionRejected,
                    LanRuntimeFailureOperation.PeerDiscoveryRejected,
                    LanRuntimeFailureOperation.ItemFailed,
                    -> Timber.w("LAN event rejected: %s", failure.operation)

                    null -> Unit
                }
            }
        }
    }

    override fun startServices() {
        appScope.launch(dispatcherProvider.io) {
            if (preferences.lanShareEnabledValue()) {
                runtime.startServices(lanShareDeviceName.value)
                refreshPeers()
            }
        }
    }

    override fun stopServices() {
        _runtimeState.value = LanShareRuntimeState.Stopped
        appScope.launch(dispatcherProvider.io) {
            runtime.stopServices()
        }
    }

    override fun pairWorkspacePeer(device: DiscoveredDevice) = runWorkspaceMirrorCommand {
        beginPairing(device)
    }

    private fun beginPairing(device: DiscoveredDevice) {
        engine.beginLanPairing(device.deviceId, clockMillis(), engine.lanProtocolLimits().pairingTtlMs)
    }

    override fun receiveWorkspaceFrom(device: DiscoveredDevice) = runWorkspaceMirrorCommand {
        engine.armWorkspaceMirror(device.deviceId)
    }

    override fun cancelWorkspaceReceive() = runWorkspaceMirrorCommand {
        engine.cancelWorkspaceMirrorReceive()
    }

    override fun sendWorkspaceTo(device: DiscoveredDevice) = runWorkspaceMirrorCommand {
        outgoingMirrorStatus.value = WorkspaceMirrorStatus.Sending
        engine.sendWorkspaceMirror(authenticatedSession(device.deviceId))
        outgoingMirrorStatus.value = WorkspaceMirrorStatus.Complete
    }

    private suspend fun authenticatedSession(peerId: String): String {
        val limits = engine.lanProtocolLimits()
        val request = engine.beginLanSession(peerId, clockMillis(), limits.sessionTtlMs)
        engine.confirmLanSession(request.sessionId, deviceKey.sign(request), clockMillis())
        val authenticated = withTimeoutOrNull(request.deadlineMs - clockMillis()) {
            runtime.inbox.first { inbox ->
                inbox.activeSessions.any {
                    it.sessionId == request.sessionId && it.peerDeviceId == peerId &&
                        it.phase == LanSessionPhase.Authenticated
                }
            }
        }
        checkNotNull(authenticated) { "The peer did not authenticate the session before it expired." }
        return request.sessionId
    }

    private fun runWorkspaceMirrorCommand(block: suspend () -> Unit) {
        appScope.launch(dispatcherProvider.io) {
            if (!mirrorCommand.tryLock()) return@launch
            try {
                outgoingMirrorStatus.value = null
                check(preferences.lanShareEnabledValue()) { "LAN share is disabled in settings." }
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val diagnostic = (error as? EngineCommandFailureException)?.run { failure.diagnostic }
                    ?: error.message
                    ?: error.javaClass.simpleName
                outgoingMirrorStatus.value = WorkspaceMirrorStatus.Failed(diagnostic)
            } finally {
                mirrorCommand.unlock()
            }
        }
    }

    override suspend fun sendMemo(device: DiscoveredDevice, content: String, timestamp: Long): Result<Unit> =
        withContext(dispatcherProvider.io) {
            try {
                check(preferences.lanShareEnabledValue()) { "LAN share is disabled in settings." }
                refreshPeers()
                if (_trustedPeers.value.none { peer -> peer.deviceId == device.deviceId }) {
                    beginPairing(device)
                    _transferState.value = ShareTransferState.WaitingPairing(device.name)
                    return@withContext Result.success(Unit)
                }

                _transferState.value = ShareTransferState.Sending
                val attachments = engine.renderMarkdown(content).localAttachments().mapIndexed { index, attachment ->
                    prepareAttachment(index, attachment)
                }
                val sessionId = authenticatedSession(device.deviceId)

                val shape = engine.lanTransferShape()
                val contentBytes = content.encodeToByteArray()
                val batchId = randomId()
                val itemPlan =
                    LanSendItemPlan(
                        timestampMs = timestamp,
                        contentDigest = contentBytes.sha256Hex(),
                        contentBytes = contentBytes.size.toULong(),
                        title = content.lineSequence().firstOrNull()?.take(MAX_TITLE_CHARS).orEmpty(),
                        attachments = attachments.map(PreparedAttachment::plan),
                    )
                engine.prepareLanBatch(sessionId, batchId, listOf(itemPlan))
                outgoingPayloads[batchId] =
                    OutgoingPayload(
                        sessionId,
                        batchId,
                        device.deviceId,
                        device.name,
                        contentBytes,
                        attachments,
                        shape,
                        itemPlan,
                    )
                _transferState.value = ShareTransferState.WaitingApproval(device.name)
                Result.success(Unit)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _transferState.value = error.toTransferState(device.name)
                Result.failure(error)
            }
        }

    override fun confirmPairing(pairingId: String) {
        appScope.launch(dispatcherProvider.io) {
            executeCommand {
                val challenge = runtime.inbox.value.pairingChallenges.single { it.pairingId == pairingId }
                engine.confirmLanPairing(pairingId, deviceKey.sign(challenge), clockMillis())
                refreshPeers()
                _transferState.value = ShareTransferState.Idle
            }
        }
    }

    override fun declinePairing(pairingId: String) {
        appScope.launch(dispatcherProvider.io) {
            executeCommand {
                engine.declineLanPairing(pairingId)
                _transferState.value = ShareTransferState.Idle
            }
        }
    }

    override fun approveIncoming(sessionId: String, batchId: String) {
        appScope.launch(dispatcherProvider.io) {
            executeCommand {
                engine.approveLanBatch(
                    sessionId,
                    batchId,
                    clockMillis(),
                    engine.lanProtocolLimits().approvalTtlMs,
                )
            }
        }
    }

    override fun rejectIncoming(sessionId: String, batchId: String) {
        appScope.launch(dispatcherProvider.io) {
            executeCommand { engine.rejectLanBatch(sessionId, batchId, clockMillis()) }
        }
    }

    override fun revokePeer(deviceId: String) {
        appScope.launch(dispatcherProvider.io) {
            executeCommand {
                engine.revokeLanPeer(deviceId, clockMillis())
                refreshPeers()
            }
        }
    }

    override fun resetTransferState() {
        _transferState.value = ShareTransferState.Idle
    }

    override suspend fun setLanShareEnabled(enabled: Boolean) {
        withContext(dispatcherProvider.io) {
            preferences.updateLanShareEnabled(enabled)
            if (enabled) {
                runtime.startServices(lanShareDeviceName.value)
            } else {
                runtime.stopServices()
            }
        }
    }

    override suspend fun setLanShareDeviceName(deviceName: String) {
        withContext(dispatcherProvider.io) {
            val normalized = deviceName.filterNot(Char::isISOControl).trim().take(MAX_DEVICE_NAME_CHARS)
            preferences.updateLanShareDeviceName(normalized)
            if (preferences.lanShareEnabledValue()) {
                runtime.startServices(resolvedDeviceName(normalized.ifEmpty { null }))
            }
        }
    }

    private fun publishInbox(inbox: LanRuntimeInbox) {
        _incomingBatches.value =
            inbox.batchRecoveries
                .filter { recovery ->
                    recovery.drive != LanReceivedBatchDrive.Rejected &&
                        recovery.drive != LanReceivedBatchDrive.Complete &&
                        recovery.drive != LanReceivedBatchDrive.ApprovalExpired
                }.map(LanBatchRecovery::toDomain) +
            inbox.pendingBatches.map(LanPendingBatch::toDomain)
        refreshPeers()
        inbox.outgoingBatches.forEach { batch ->
            when (batch.drive) {
                LanOutgoingBatchDrive.AwaitingDecision,
                LanOutgoingBatchDrive.Complete,
                -> Unit

                LanOutgoingBatchDrive.Sendable -> {
                    publishOutgoingProgress(batch)
                    transmitOnce(batch.batchId)
                }

                LanOutgoingBatchDrive.AwaitingReport -> publishOutgoingProgress(batch)

                LanOutgoingBatchDrive.NeedsRebind -> rebindOutgoing(batch.batchId)

                LanOutgoingBatchDrive.Rejected,
                LanOutgoingBatchDrive.Failed,
                -> {
                    val failedPayload = outgoingPayloads.remove(batch.batchId)
                    if (failedPayload != null) {
                        val failureCode = batch.failureCode
                        _transferState.value =
                            ShareTransferState.Error(
                                if (failureCode != null) {
                                    ShareTransferErrorPolicy.refusal(failureCode, failedPayload.deviceName)
                                } else {
                                    ShareTransferErrorPolicy.transferRejected(failedPayload.deviceName)
                                },
                            )
                    }
                }
            }
        }
    }

    /**
     * Rebinds a suspended outgoing batch to a fresh session: the durable batch id and the exact
     * same item plan are re-prepared so the receiver sees recovery, never a new batch. The
     * next Sendable drive resumes transmission of only the unconfirmed chunks.
     */
    private fun rebindOutgoing(batchId: String) {
        val payload = outgoingPayloads[batchId] ?: return
        if (!rebindingOutgoing.add(batchId)) return
        appScope.launch(dispatcherProvider.io) {
            try {
                val sessionId = authenticatedSession(payload.deviceId)
                engine.prepareLanBatch(sessionId, payload.batchId, listOf(payload.plan))
                outgoingPayloads[batchId] = payload.copy(sessionId = sessionId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _transferState.value = error.toTransferState(payload.deviceName)
            } finally {
                rebindingOutgoing.remove(batchId)
            }
        }
    }

    /** Progress is a durable fact: confirmed bytes over planned bytes, never wire traffic. */
    private fun publishOutgoingProgress(batch: LanOutgoingBatch) {
        if (!outgoingPayloads.containsKey(batch.batchId)) return
        if (batch.totalBytes == 0uL) return
        _transferState.value =
            ShareTransferState.Transferring(
                (batch.confirmedBytes.toFloat() / batch.totalBytes.toFloat()).coerceIn(0f, 1f),
            )
    }

    private fun transmitOnce(batchId: String) {
        val payload = outgoingPayloads[batchId] ?: return
        if (!transmitting.add(batchId)) return
        appScope.launch(dispatcherProvider.io) {
            try {
                payload.content.inputStream().use { input ->
                    chunkSender.sendStream(payload, payload.shape.bodySlot, input, payload.content.size.toLong())
                }
                payload.attachments.forEach { attachment ->
                    val plan = attachment.plan
                    val selected = media.resolve(plan.sourceReference, attachment.kind)
                    if (selected != attachment.location) throw FileNotFoundException("Attachment selection changed")
                    openAttachment(selected).use { input ->
                        chunkSender.sendStream(payload, plan.slot, input, plan.sizeBytes.toLong())
                    }
                }
                // A later rebind or refusal owns its own outcome.
                if (outgoingPayloads.remove(batchId, payload)) {
                    _transferState.value = ShareTransferState.Success(payload.deviceName)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _transferState.value = error.toTransferState(payload.deviceName)
            } finally {
                transmitting.remove(batchId)
            }
        }
    }

    /** Chunks outbound payloads through the Rust-owned in-flight window. */
    private val chunkSender = LanChunkSender()

    private inner class LanChunkSender {
        fun sendStream(payload: OutgoingPayload, slot: UInt, input: InputStream, sizeBytes: Long) {
            val width = payload.shape.chunkPlaintextBytes.toInt()
            val missing = engine.lanUnconfirmedBatchChunks(payload.batchId, 0u, slot).toHashSet()
            val limit = payload.shape.maxInflightChunks.toInt()
            val group = ArrayList<LanChunkSend>(limit)
            var remaining = sizeBytes
            var index = 0
            while (remaining > 0L) {
                val expected = minOf(width.toLong(), remaining).toInt()
                val chunk = input.readExactly(expected)
                if (index.toUInt() in missing) {
                    group.add(
                        LanChunkSend(
                            payload.sessionId,
                            payload.batchId,
                            0u,
                            slot,
                            index.toUInt(),
                            chunk,
                        ),
                    )
                    if (group.size == limit) drainChunkGroup(group)
                }
                remaining -= expected
                index++
            }
            drainChunkGroup(group)
        }

        private fun drainChunkGroup(group: ArrayList<LanChunkSend>) {
            if (group.isEmpty()) return
            engine.sendLanBatchChunks(group.toList())
            group.clear()
        }
    }

    private suspend fun prepareAttachment(index: Int, attachment: MarkdownAttachment): PreparedAttachment {
        val reference = attachment.destination
        val location = media.resolve(reference, attachment.mediaClass)
            ?: throw FileNotFoundException("Attachment is not available in the selected directory")
        val measured = openAttachment(location).use { it.measureSha256() }
        val plan = LanAttachmentPlan(
            slot = index.toUInt(),
            sourceReference = reference,
            name = reference.substringAfterLast('/'),
            digest = measured.digest,
            sizeBytes = measured.length,
        )
        return PreparedAttachment(attachment.mediaClass, location, plan)
    }

    private fun openAttachment(location: String): InputStream = if (location.startsWith('/')) {
        File(location).inputStream()
    } else {
        context.contentResolver.openInputStream(location.toUri())
            ?: throw FileNotFoundException("Attachment provider did not return a stream")
    }

    private fun refreshPeers() {
        // Peer truth is engine-durable; with no installed adapter the session answers an empty
        // page atomically, and the first post-attach inbox generation repopulates the list.
        _trustedPeers.value =
            engine.listLanPeers().peers
                .filterNot(LanPeer::revoked)
                .map { peer -> LanTrustedPeer(peer.deviceId, peer.displayName, peer.pairedAtMs) }
    }

    private inline fun executeCommand(block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            _transferState.value = error.toTransferState(null)
        }
    }

    private data class PreparedAttachment(val kind: MediaClass, val location: String, val plan: LanAttachmentPlan)

    private data class OutgoingPayload(
        val sessionId: String,
        val batchId: String,
        val deviceId: String,
        val deviceName: String,
        val content: ByteArray,
        val attachments: List<PreparedAttachment>,
        val shape: LanTransferShape,
        /** The durable batch plan: re-prepared verbatim on session rebind, never rebuilt. */
        val plan: LanSendItemPlan,
    )

    private companion object {
        const val MAX_DEVICE_NAME_CHARS = 64
        const val MAX_TITLE_CHARS = 160
    }
}

private suspend fun LomoLanSharePreferencesStore.lanShareEnabledValue(): Boolean = lanShareEnabled.first()

private fun resolvedDeviceName(stored: String?): String {
    val storedName = stored?.trim()
    if (!storedName.isNullOrEmpty()) return storedName
    return Build.MODEL.orEmpty().trim().ifEmpty { "Android" }
}

private fun LanPairingChallenge.toDomain() =
    LanPairingRequest(pairingId, peerDeviceId, peerDisplayName, shortCode, deadlineMs)

private fun LanPendingBatch.toDomain() = preview.toDomain(sessionId, LanBatchDecision.Pending, emptyList(), 0uL)

private fun LanBatchRecovery.toDomain() = preview.toDomain(
    sessionId,
    when (decision) {
        LanReceivedBatchDecision.Pending -> LanBatchDecision.Pending
        LanReceivedBatchDecision.Approved -> LanBatchDecision.Approved
        LanReceivedBatchDecision.Rejected -> LanBatchDecision.Rejected
    },
    items.map { item ->
        when (item) {
            is LanReceivedItemRecovery.Pending ->
                LanReceivedItemResult.Pending(item.itemId, item.itemIndex.toInt())

            is LanReceivedItemRecovery.Committed ->
                LanReceivedItemResult.Committed(item.itemId, item.itemIndex.toInt(), item.memoId)

            is LanReceivedItemRecovery.Failed ->
                LanReceivedItemResult.Failed(item.itemId, item.itemIndex.toInt(), item.code)
        }
    },
    confirmedBytes,
)

private fun LanBatchPreview.toDomain(
    sessionId: String,
    decision: LanBatchDecision,
    items: List<LanReceivedItemResult>,
    confirmedBytes: ULong,
) = LanIncomingBatch(
    sessionId = sessionId,
    batchId = batchId,
    senderDeviceId = senderDeviceId,
    senderDisplayName = senderDisplayName,
    itemCount = itemCount.toInt(),
    attachmentCount = attachmentCount.toInt(),
    totalBytes = totalBytes.toLong(),
    titles = titles,
    decision = decision,
    items = items,
    confirmedBytes = confirmedBytes.toLong(),
)

private fun randomId(): String = ByteArray(RANDOM_ID_BYTES).also(SecureRandom()::nextBytes).toHexLower()

private fun Exception.toTransferState(deviceName: String?): ShareTransferState.Error = ShareTransferState.Error(
    when (this) {
        is EngineCommandFailureException ->
            ShareTransferErrorPolicy.fromEngineFailure(failure, deviceName)

        is FileNotFoundException -> ShareTransferErrorPolicy.missingAttachments(1)

        else -> ShareTransferErrorPolicy.protocolFailed(deviceName, message)
    },
)
