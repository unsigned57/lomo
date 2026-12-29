package com.lomo.data.engine.lan

import android.content.Context
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.share.LanShareDiscoveryCoordinator
import com.lomo.data.share.LanShareMulticastLockLease
import com.lomo.data.share.LanShareMulticastLockManager
import com.lomo.data.share.LanShareMulticastLockOwner
import com.lomo.data.share.NsdDiscoveryService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

internal enum class LanRuntimeFailureOperation {
    Permission,
    Topology,
    Network,
    ServiceFailed,
    Discovery,
    ConnectionRejected,
    ItemFailed,
    PeerDiscoveryRejected,
}

internal data class LanRuntimeFailure(val operation: LanRuntimeFailureOperation, val diagnostic: String)

internal data class LanPlatformNetworkSnapshot(val permissionGranted: Boolean, val candidates: List<LanBindCandidate>)

internal interface LanRuntimeNetworkMonitor {
    fun snapshot(): LanPlatformNetworkSnapshot

    fun start(onChanged: (LanPlatformNetworkSnapshot) -> Unit)

    fun stop()
}

internal interface LanRuntimeMulticastLease {
    fun acquireService()

    fun releaseService()

    fun acquireDiscovery()

    fun releaseDiscovery()
}

internal interface LanCoordinatorEngine {
    val installedGeneration: StateFlow<Long?>

    fun configureLanIdentity(identity: LanDeviceIdentity): LanLocalIdentity

    fun updateLanNetworkSnapshot(snapshot: LanNetworkFacts)

    fun updateLanDiscoverySnapshot(snapshot: LanDiscoveryFacts)

    fun listLanDiscoveredPeers(): List<LanDiscoveredPeer>

    fun startLanService(): LanServiceState

    fun stopLanService(): LanServiceState

    fun lanProtocolLimits(): LanProtocolLimits

    suspend fun awaitLanInbox(lastGeneration: ULong, timeoutMs: ULong): LanInboxWait

    fun confirmLanSession(sessionId: String, signature: ByteArray, nowMs: Long)

    fun resolveReceivedLanItem(batchId: String, itemIndex: UInt, resolution: LanReceivedItemResolution)
}

internal sealed interface LanReceivedItemResolution {
    data class Commit(val nowMs: Long) : LanReceivedItemResolution

    data class Fail(val code: String) : LanReceivedItemResolution
}

private class ManagedLanCoordinatorEngine(private val engine: ManagedEngineSession) : LanCoordinatorEngine {
    override val installedGeneration = engine.installedGeneration

    override fun configureLanIdentity(identity: LanDeviceIdentity): LanLocalIdentity =
        engine.configureLanIdentity(identity)

    override fun updateLanNetworkSnapshot(snapshot: LanNetworkFacts) = engine.updateLanNetworkSnapshot(snapshot)

    override fun updateLanDiscoverySnapshot(snapshot: LanDiscoveryFacts) = engine.updateLanDiscoverySnapshot(snapshot)

    override fun listLanDiscoveredPeers(): List<LanDiscoveredPeer> = engine.listLanDiscoveredPeers()

    override fun startLanService(): LanServiceState = engine.startLanService()

    override fun stopLanService(): LanServiceState = engine.stopLanService()

    override fun lanProtocolLimits(): LanProtocolLimits = engine.lanProtocolLimits()

    override suspend fun awaitLanInbox(lastGeneration: ULong, timeoutMs: ULong): LanInboxWait =
        engine.awaitLanInbox(lastGeneration, timeoutMs)

    override fun confirmLanSession(sessionId: String, signature: ByteArray, nowMs: Long) =
        engine.confirmLanSession(sessionId, signature, nowMs)

    override fun resolveReceivedLanItem(batchId: String, itemIndex: UInt, resolution: LanReceivedItemResolution) {
        when (resolution) {
            is LanReceivedItemResolution.Commit -> engine.commitReceivedLanItem(batchId, itemIndex, resolution.nowMs)
            is LanReceivedItemResolution.Fail -> engine.failReceivedLanItem(batchId, itemIndex, resolution.code)
        }
    }
}

private class AndroidLanRuntimeMulticastLease(context: Context) : LanRuntimeMulticastLease {
    private val manager =
        LanShareMulticastLockManager(
            requireNotNull(context.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager) {
                "WiFi service is unavailable; LAN share cannot acquire a multicast lock"
            },
        )
    private val lease =
        LanShareMulticastLockLease(
            acquireLock = manager::acquire,
            releaseLock = manager::releaseIfHeld,
        )

    override fun acquireService() = lease.acquire(LanShareMulticastLockOwner.Service)

    override fun releaseService() = lease.release(LanShareMulticastLockOwner.Service)

    override fun acquireDiscovery() = lease.acquire(LanShareMulticastLockOwner.Discovery)

    override fun releaseDiscovery() = lease.release(LanShareMulticastLockOwner.Discovery)
}

/**
 * Android platform adapter around the Rust LAN owner.
 *
 * Android supplies only validated permission/network/NSD facts and Keystore signatures. Rust owns
 * identity, pairing, session, batch, chunk, commit and recovery truth.
 */
internal class LanRuntimeCoordinator internal constructor(
    private val engine: LanCoordinatorEngine,
    private val discovery: LanShareDiscoveryCoordinator,
    private val deviceKey: LanDeviceKey,
    private val scope: CoroutineScope,
    private val networkMonitor: LanRuntimeNetworkMonitor,
    private val multicastLease: LanRuntimeMulticastLease,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    internal constructor(
        context: Context,
        engine: ManagedEngineSession,
        discovery: NsdDiscoveryService,
        deviceKey: LanDeviceKey,
        scope: CoroutineScope,
    ) : this(
        engine = ManagedLanCoordinatorEngine(engine),
        discovery = discovery,
        deviceKey = deviceKey,
        scope = scope,
        networkMonitor = AndroidLanRuntimeNetworkMonitor(context),
        multicastLease = AndroidLanRuntimeMulticastLease(context),
    )

    private val revision = AtomicLong(0)
    private val lifecycle = Any()
    private val _inbox = MutableStateFlow(emptyRuntimeInbox())
    private val _discoveredPeers = MutableStateFlow<List<LanDiscoveredPeer>>(emptyList())
    private val _serviceState = MutableStateFlow(LanServiceState(LanServicePhase.Stopped, null))
    private val _failure = MutableStateFlow<LanRuntimeFailure?>(null)
    private var identity: InstalledIdentity? = null
    private val observations = Observations()
    private var requestedName: String? = null
    private var discoveryName: String? = null
    private var registration: Registration? = null
    private var discoveryNetwork: LanPlatformNetworkSnapshot? = null

    val inbox: StateFlow<LanRuntimeInbox> = _inbox.asStateFlow()
    val discoveredPeers: StateFlow<List<LanDiscoveredPeer>> = _discoveredPeers.asStateFlow()
    val serviceState: StateFlow<LanServiceState> = _serviceState.asStateFlow()
    val failure: StateFlow<LanRuntimeFailure?> = _failure.asStateFlow()

    fun startServices(displayName: String): Boolean = synchronized(lifecycle) {
        requestedName = displayName
        reconcile(LanRuntimeFailureOperation.ServiceFailed)
    }

    fun startDiscovery(displayName: String): Boolean = synchronized(lifecycle) {
        discoveryName = displayName
        reconcile(LanRuntimeFailureOperation.Discovery)
    }

    private fun reconcile(operation: LanRuntimeFailureOperation): Boolean {
        val name = requestedName ?: discoveryName ?: return false
        return try {
            observations.watchInstallation()
            val generation = engine.installedGeneration.value
            if (identity?.generation != generation) {
                stopActualDiscovery()
                stopActualService()
                _inbox.value = emptyRuntimeInbox()
                identity = null
            }
            if (generation == null) return false
            // A rename must reach future pairing dialogs before NSD advertises the new name.
            if (identity?.run { local.displayName } != name) {
                identity = InstalledIdentity(generation, engine.configureLanIdentity(deviceKey.publicIdentity(name)))
            }
            val network = usableNetwork() ?: return false
            if (requestedName?.let { reconcileService(network, it) } == false) return false
            discoveryName == null || reconcileDiscovery(network)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportFailure(operation, error.lanRuntimeDiagnostic())
            // behavior-contract: silent-result-ok: failed startup is also published on the runtime failure stream.
            false
        }
    }

    fun stopServices() = synchronized(lifecycle) {
        requestedName = null
        discoveryName = null
        observations.stopMonitoring()
        stopActualDiscovery()
        stopActualService()
        _failure.value = null
    }

    fun stopDiscovery() = synchronized(lifecycle) {
        discoveryName = null
        stopActualDiscovery()
        if (requestedName == null) observations.stopMonitoring()
    }

    override fun close() = stopServices()

    private data class InstalledIdentity(val generation: Long, val local: LanLocalIdentity)

    private data class Registration(val network: LanPlatformNetworkSnapshot, val name: String)

    private fun usableNetwork(): LanPlatformNetworkSnapshot? {
        val snapshot = networkMonitor.snapshot()
        engine.publishNetwork(revision, snapshot)
        when {
            !snapshot.permissionGranted ->
                reportFailure(LanRuntimeFailureOperation.Permission, "local-network permission is not granted")

            snapshot.candidates.isEmpty() ->
                reportFailure(LanRuntimeFailureOperation.Topology, "no eligible LAN network candidate is available")

            else -> return snapshot
        }
        return null
    }

    private fun reconcileService(network: LanPlatformNetworkSnapshot, displayName: String): Boolean {
        val requested = Registration(network, displayName)
        if (registration == requested) return true
        return try {
            // A rename replaces the NSD announcement, leaving transfers and scanning alone.
            if (registration?.network != network) {
                if (registration != null) stopActualService()
                multicastLease.acquireService()
                registration = requested
                _serviceState.value = engine.startLanService()
            }
            val listener = _serviceState.value
            check(listener.phase == LanServicePhase.Listening) { "Rust LAN listener did not enter Listening" }
            val port = listener.listenAddress?.run { substringAfterLast(':').toIntOrNull() }
                ?: error("Rust LAN listener did not return a numeric port")
            val registered = discovery.registerService(
                port = port,
                deviceName = requested.name,
                deviceId = checkNotNull(identity).local.deviceId,
                protocolVersion = engine.lanProtocolLimits().protocolVersion,
            )
            check(registered) { "NSD registration failed" }
            registration = requested
            observations.startListenerPolling()
            _failure.value = null
            true
        } catch (cancelled: CancellationException) {
            stopActualService()
            throw cancelled
        } catch (error: Exception) {
            reportFailure(LanRuntimeFailureOperation.ServiceFailed, error.lanRuntimeDiagnostic())
            // behavior-contract: silent-result-ok: the UI receives the failure and the caller sees false.
            false
        }
    }

    private fun reconcileDiscovery(network: LanPlatformNetworkSnapshot): Boolean {
        if (discoveryNetwork == network) return true
        if (discoveryNetwork != null) stopActualDiscovery()
        return try {
            multicastLease.acquireDiscovery()
            discoveryNetwork = network
            check(discovery.startDiscovery(checkNotNull(identity).local.deviceId)) { "NSD discovery did not start" }
            observations.startDiscoveryPolling()
            _failure.value = null
            true
        } catch (cancelled: CancellationException) {
            stopActualDiscovery()
            throw cancelled
        } catch (error: Exception) {
            reportFailure(LanRuntimeFailureOperation.Discovery, error.lanRuntimeDiagnostic())
            // behavior-contract: silent-result-ok: the UI receives the failure and the caller sees false.
            false
        }
    }

    private inner class Observations {
        private var listenerJob: Job? = null
        private var discoveryJob: Job? = null

        private var installation: Job? = null

        fun watchInstallation() {
            if (installation != null) return
            installation = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                engine.installedGeneration.collect { generation ->
                    synchronized(lifecycle) {
                        if (isActive && identity?.generation != generation) {
                            reconcile(LanRuntimeFailureOperation.ServiceFailed)
                        }
                    }
                }
            }
            networkMonitor.start {
                scope.launch(dispatcher) {
                    synchronized(lifecycle) { reconcile(LanRuntimeFailureOperation.Network) }
                }
            }
            installation?.start()
        }

        fun stopMonitoring() {
            installation?.cancel()
            installation = null
            networkMonitor.stop()
        }

        fun startListenerPolling() {
            if (listenerJob != null) return
            val owner = checkNotNull(identity)
            listenerJob = scope.launch(dispatcher) {
                var generation = 0uL
                var seenRejections = 0uL
                try {
                    while (isActive) {
                        // behavior-contract: loop-io-ok: bounded wait for the next inbox generation
                        val observed = engine.awaitLanInbox(generation, INBOX_RECONCILE_TIMEOUT_MS)
                        if (!isActive || owner.generation != engine.installedGeneration.value) break
                        if (observed.rejectedConnectionCount > seenRejections) {
                            seenRejections = observed.rejectedConnectionCount
                            reportFailure(
                                LanRuntimeFailureOperation.ConnectionRejected,
                                observed.lastRejectionDiagnostic ?: "an inbound LAN connection was rejected",
                            )
                        }
                        if (observed.generation != generation) {
                            generation = observed.generation
                            val snapshot = checkNotNull(observed.inbox) {
                                "An advanced inbox generation must carry its snapshot"
                            }
                            publishInboxAndProcess(snapshot)
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    synchronized(lifecycle) {
                        if (isActive && owner.generation == engine.installedGeneration.value) {
                            reportFailure(LanRuntimeFailureOperation.ServiceFailed, error.lanRuntimeDiagnostic())
                        }
                    }
                }
            }
        }

        fun startDiscoveryPolling() {
            if (discoveryJob != null) return
            discoveryJob = scope.launch(dispatcher) {
                coroutineScope {
                    launch {
                        var seenRejected = 0
                        discovery.rejectedRecordCount.collect { count ->
                            if (count > seenRejected) {
                                seenRejected = count
                                reportFailure(
                                    LanRuntimeFailureOperation.PeerDiscoveryRejected,
                                    "malformed NSD record discarded ($count total)",
                                )
                            }
                        }
                    }
                    try {
                        discovery.discoveredDevices.collect {
                            _discoveredPeers.value = publishDiscoverySnapshot(engine, discovery, revision)
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        reportFailure(LanRuntimeFailureOperation.Discovery, error.lanRuntimeDiagnostic())
                    }
                }
            }
        }

        private fun publishInboxAndProcess(observed: LanRuntimeInbox) {
            _inbox.value = observed
            observed.sessionChallenges.forEach { challenge ->
                // behavior-contract: loop-io-ok: no bulk session-confirm API; each iteration is one bounded session id
                try {
                    engine.confirmLanSession(
                        challenge.sessionId,
                        deviceKey.sign(challenge),
                        clockMillis(),
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    reportFailure(
                        LanRuntimeFailureOperation.ConnectionRejected,
                        "session ${challenge.sessionId} confirmation failed: ${error.lanRuntimeDiagnostic()}",
                    )
                }
            }
            observed.committableItems.forEach { item ->
                // behavior-contract: loop-io-ok: no bulk received-item commit API; each iteration is one bounded item
                try {
                    engine.resolveReceivedLanItem(
                        item.batchId,
                        item.itemIndex,
                        LanReceivedItemResolution.Commit(clockMillis()),
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val diagnostic = error.lanRuntimeDiagnostic()
                    engine.resolveReceivedLanItem(
                        item.batchId,
                        item.itemIndex,
                        LanReceivedItemResolution.Fail(diagnostic),
                    )
                    reportFailure(
                        LanRuntimeFailureOperation.ItemFailed,
                        "received item ${item.batchId}:${item.itemIndex} failed to commit: $diagnostic",
                    )
                }
            }
            // Post-action state arrives as the next generation's single observation: engine-side
            // mutations bump the pump generation, so no second pull is needed here.
        }

        fun stopListener() {
            listenerJob?.cancel()
            listenerJob = null
        }

        fun stopDiscovery() {
            discoveryJob?.cancel()
            discoveryJob = null
            _discoveredPeers.value = emptyList()
        }
    }

    private fun stopActualService() {
        observations.stopListener()
        if (_serviceState.value.phase != LanServicePhase.Stopped) {
            // A retired adapter has already closed its own listener. Never stop the new owner here.
            _serviceState.value = if (identity?.generation == engine.installedGeneration.value) {
                engine.stopLanService()
            } else {
                LanServiceState(LanServicePhase.Stopped, null)
            }
        }
        if (registration != null) multicastLease.releaseService()
        registration = null
        discovery.unregisterService()
    }

    private fun stopActualDiscovery() {
        observations.stopDiscovery()
        if (discoveryNetwork != null) {
            discovery.stopDiscovery()
            multicastLease.releaseDiscovery()
        }
        discoveryNetwork = null
    }

    private fun reportFailure(operation: LanRuntimeFailureOperation, diagnostic: String) {
        _failure.value = LanRuntimeFailure(operation, diagnostic)
        when (operation) {
            LanRuntimeFailureOperation.Discovery -> stopActualDiscovery()

            LanRuntimeFailureOperation.Permission,
            LanRuntimeFailureOperation.Topology,
            LanRuntimeFailureOperation.Network,
            -> {
                stopActualService()
                stopActualDiscovery()
            }

            LanRuntimeFailureOperation.ServiceFailed -> stopActualService()

            LanRuntimeFailureOperation.ConnectionRejected,
            LanRuntimeFailureOperation.ItemFailed,
            LanRuntimeFailureOperation.PeerDiscoveryRejected,
            -> Unit
        }
    }

    private companion object {
        const val INBOX_RECONCILE_TIMEOUT_MS = 30_000uL
    }
}

private fun LanCoordinatorEngine.publishNetwork(revision: AtomicLong, snapshot: LanPlatformNetworkSnapshot) {
    updateLanNetworkSnapshot(
        LanNetworkFacts(
            revision = revision.incrementAndGet().toULong(),
            localNetworkPermissionGranted = snapshot.permissionGranted,
            candidates = snapshot.candidates,
        ),
    )
}

private fun publishDiscoverySnapshot(
    engine: LanCoordinatorEngine,
    discovery: LanShareDiscoveryCoordinator,
    revision: AtomicLong,
): List<LanDiscoveredPeer> {
    val protocolVersion = engine.lanProtocolLimits().protocolVersion
    val peers =
        discovery.discoveredDevices.value.map { device ->
            LanDiscoveredPeer(
                deviceId = device.deviceId,
                displayName = device.name,
                host = device.host,
                port = device.port.toUInt(),
                protocolVersion = protocolVersion,
            )
        }
    engine.updateLanDiscoverySnapshot(
        LanDiscoveryFacts(revision.incrementAndGet().toULong(), peers),
    )
    return engine.listLanDiscoveredPeers()
}

private fun Throwable.lanRuntimeDiagnostic(): String = when (this) {
    is com.lomo.domain.model.EngineCommandFailureException ->
        "${failure.category.wireValue}/${failure.code}: ${failure.diagnostic}"

    else -> message ?: this::class.simpleName.orEmpty()
}

private fun emptyRuntimeInbox() = LanRuntimeInbox(
    pairingChallenges = emptyList(),
    sessionChallenges = emptyList(),
    activeSessions = emptyList(),
    pendingBatches = emptyList(),
    batchRecoveries = emptyList(),
    committableItems = emptyList(),
    outgoingBatches = emptyList(),
)
