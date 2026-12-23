package com.lomo.data.engine.lan

import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.DiscoveredDevice
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LanRuntimeCoordinatorTest : DataFunSpec() {
    init {
        test("reopening the same workspace publishes the new listener, and disabled sharing stays offline") {
            runTest {
                val engine = FakeLanCoordinatorEngine()
                val directory = FakeDiscoveryCoordinator()
                val coordinator = LanRuntimeCoordinator(
                    engine = engine,
                    discovery = directory,
                    deviceKey = FakeLanDeviceKey(),
                    scope = backgroundScope,
                    networkMonitor = FakeLanRuntimeNetworkMonitor(
                        LanPlatformNetworkSnapshot(true, listOf(LanBindCandidate("192.168.1.8", 0u))),
                    ),
                    multicastLease = FakeLanRuntimeMulticastLease(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
                coordinator.startServices("Library")
                coordinator.startDiscovery("Library")
                runCurrent()
                directory.advertisement shouldBe ("Library" to 1201)
                engine.installedGeneration.value = 2
                runCurrent()
                directory.advertisement shouldBe ("Library" to 1202)
                directory.scanning shouldBe true
                engine.installedGeneration.value = null
                runCurrent()
                directory.advertisement shouldBe null
                directory.scanning shouldBe false
                engine.installedGeneration.value = 3
                runCurrent()
                directory.advertisement shouldBe ("Library" to 1203)
                coordinator.stopServices()
                engine.installedGeneration.value = 4
                runCurrent()
                directory.advertisement shouldBe null
                directory.scanning shouldBe false
            }
        }

        test("given permission is absent when services start then coordinator fails before Rust start") {
            val engine = FakeLanCoordinatorEngine()
            val network = FakeLanRuntimeNetworkMonitor(
                snapshot = LanPlatformNetworkSnapshot(permissionGranted = false, candidates = emptyList()),
            )
            val lease = FakeLanRuntimeMulticastLease()
            val coordinator = coordinator(engine, network, lease)

            runTest {
                coordinator.startServices("Phone") shouldBe false
            }

            engine.startCalls shouldBe 0
            lease.acquireServiceCalls shouldBe 0
            coordinator.failure.value?.operation shouldBe LanRuntimeFailureOperation.Permission
        }

        test("given the inbox returns work before a wait failure then work completes and the failure is observable") {
            val challenge = LanSessionChallenge(
                sessionId = "session-1",
                peerDeviceId = "peer-1",
                transcriptToSign = byteArrayOf(7),
                deadlineMs = 10_000,
            )
            val engine = FakeLanCoordinatorEngine(
                inboxes = ArrayDeque(
                    listOf(
                        LanRuntimeInbox(
                            pairingChallenges = emptyList(),
                            sessionChallenges = listOf(challenge),
                            activeSessions = emptyList(),
                            pendingBatches = emptyList(),
                            batchRecoveries = emptyList(),
                            committableItems = listOf(LanCommittableItem("batch-1", 0u)),
                            outgoingBatches = emptyList(),
                        ),
                    ),
                ),
                failWhenEmpty = true,
            )
            runTest {
                val coordinator = coordinator(
                    engine = engine,
                    network = FakeLanRuntimeNetworkMonitor(
                        snapshot = LanPlatformNetworkSnapshot(
                            permissionGranted = true,
                            candidates = listOf(LanBindCandidate("192.168.1.8", 0u)),
                        ),
                    ),
                    lease = FakeLanRuntimeMulticastLease(),
                    scope = backgroundScope,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )

                coordinator.startServices("Phone") shouldBe true
                runCurrent()

                engine.signedSessionIds shouldContain "session-1"
                engine.committedItems shouldContain "batch-1:0"
                coordinator.failure.value?.operation shouldBe LanRuntimeFailureOperation.ServiceFailed
            }
        }

        test("given a listening service when eligible network facts change then Rust listener rebinds") {
            val engine = FakeLanCoordinatorEngine()
            val network = FakeLanRuntimeNetworkMonitor(
                snapshot = LanPlatformNetworkSnapshot(
                    permissionGranted = true,
                    candidates = listOf(LanBindCandidate("192.168.1.8", 0u)),
                ),
            )
            val coordinator = coordinator(engine, network, FakeLanRuntimeMulticastLease())

            runTest {
                coordinator.startServices("Phone") shouldBe true
                network.emit(
                    LanPlatformNetworkSnapshot(
                        permissionGranted = true,
                        candidates = listOf(LanBindCandidate("192.168.43.1", 0u)),
                    ),
                )
                runCurrent()
                coordinator.serviceState.value.listenAddress shouldBe "192.168.43.1:1201"
                coordinator.stopServices()
            }
        }

        test(
            "given one committable item fails when the inbox processes then the sibling still commits and the service stays up",
        ) {
            val engine = FakeLanCoordinatorEngine(
                inboxes = ArrayDeque(
                    listOf(
                        LanRuntimeInbox(
                            pairingChallenges = emptyList(),
                            sessionChallenges = emptyList(),
                            activeSessions = emptyList(),
                            pendingBatches = emptyList(),
                            batchRecoveries = emptyList(),
                            committableItems = listOf(
                                LanCommittableItem("batch-1", 0u),
                                LanCommittableItem("batch-1", 1u),
                            ),
                            outgoingBatches = emptyList(),
                        ),
                    ),
                ),
                failCommits = setOf("batch-1:0"),
            )
            runTest {
                val coordinator = coordinator(
                    engine = engine,
                    network = FakeLanRuntimeNetworkMonitor(
                        snapshot = LanPlatformNetworkSnapshot(
                            permissionGranted = true,
                            candidates = listOf(LanBindCandidate("192.168.1.8", 0u)),
                        ),
                    ),
                    lease = FakeLanRuntimeMulticastLease(),
                    scope = backgroundScope,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )

                coordinator.startServices("Phone") shouldBe true
                runCurrent()

                engine.committedItems shouldContain "batch-1:1"
                engine.failedItems shouldContain "batch-1:0"
                engine.stopCalls shouldBe 0
                coordinator.serviceState.value.phase shouldBe LanServicePhase.Listening
                coordinator.failure.value?.operation shouldBe LanRuntimeFailureOperation.ItemFailed
                coordinator.stopServices()
            }
        }

        test(
            "given the pump reports rejected connections when services run then the failure is observable without stopping the service",
        ) {
            val engine = FakeLanCoordinatorEngine(
                inboxes = ArrayDeque(
                    listOf(
                        LanRuntimeInbox(
                            pairingChallenges = emptyList(),
                            sessionChallenges = emptyList(),
                            activeSessions = emptyList(),
                            pendingBatches = emptyList(),
                            batchRecoveries = emptyList(),
                            committableItems = emptyList(),
                            outgoingBatches = emptyList(),
                        ),
                    ),
                ),
                rejectionCounts = ArrayDeque(listOf(1uL)),
                rejectionDiagnostics = ArrayDeque(listOf("lan_frame_magic_invalid: bad magic")),
            )
            runTest {
                val coordinator = coordinator(
                    engine = engine,
                    network = FakeLanRuntimeNetworkMonitor(
                        snapshot = LanPlatformNetworkSnapshot(
                            permissionGranted = true,
                            candidates = listOf(LanBindCandidate("192.168.1.8", 0u)),
                        ),
                    ),
                    lease = FakeLanRuntimeMulticastLease(),
                    scope = backgroundScope,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )

                coordinator.startServices("Phone") shouldBe true
                runCurrent()

                engine.stopCalls shouldBe 0
                coordinator.serviceState.value.phase shouldBe LanServicePhase.Listening
                coordinator.failure.value?.operation shouldBe LanRuntimeFailureOperation.ConnectionRejected
                coordinator.stopServices()
            }
        }

        test(
            "given a rejected NSD record when discovery runs then the rejection is observable without stopping discovery",
        ) {
            val engine = FakeLanCoordinatorEngine()
            val discovery = FakeDiscoveryCoordinator()
            runTest {
                val coordinator = LanRuntimeCoordinator(
                    engine = engine,
                    discovery = discovery,
                    deviceKey = FakeLanDeviceKey(),
                    scope = backgroundScope,
                    networkMonitor = FakeLanRuntimeNetworkMonitor(
                        snapshot = LanPlatformNetworkSnapshot(
                            permissionGranted = true,
                            candidates = listOf(LanBindCandidate("192.168.1.8", 0u)),
                        ),
                    ),
                    multicastLease = FakeLanRuntimeMulticastLease(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                )

                coordinator.startDiscovery("Phone") shouldBe true
                discovery.rejectNextRecord()
                runCurrent()

                discovery.scanning shouldBe true
                coordinator.failure.value?.operation shouldBe LanRuntimeFailureOperation.PeerDiscoveryRejected
                coordinator.stopDiscovery()
                coordinator.stopServices()
            }
        }
    }

    private fun coordinator(
        engine: FakeLanCoordinatorEngine,
        network: FakeLanRuntimeNetworkMonitor,
        lease: FakeLanRuntimeMulticastLease,
        scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        dispatcher: CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
    ): LanRuntimeCoordinator = LanRuntimeCoordinator(
        engine = engine,
        discovery = FakeDiscoveryCoordinator(),
        deviceKey = FakeLanDeviceKey(),
        scope = scope,
        networkMonitor = network,
        multicastLease = lease,
        dispatcher = dispatcher,
    )
}

private class FakeLanDeviceKey : LanDeviceKey {
    override fun publicIdentity(displayName: String): LanDeviceIdentity =
        LanDeviceIdentity(ByteArray(65) { 4 }, displayName)

    override fun sign(challenge: LanSigningChallenge): ByteArray = challenge.transcriptToSign + 1
}

private class FakeLanRuntimeNetworkMonitor(snapshot: LanPlatformNetworkSnapshot) : LanRuntimeNetworkMonitor {
    private var current = snapshot
    private var callback: ((LanPlatformNetworkSnapshot) -> Unit)? = null
    override fun snapshot(): LanPlatformNetworkSnapshot = current

    override fun start(onChanged: (LanPlatformNetworkSnapshot) -> Unit) {
        callback = onChanged
    }

    override fun stop() = Unit

    fun emit(snapshot: LanPlatformNetworkSnapshot) {
        current = snapshot
        callback?.invoke(snapshot)
    }
}

private class FakeLanRuntimeMulticastLease : LanRuntimeMulticastLease {
    var acquireServiceCalls = 0
    override fun acquireService() {
        acquireServiceCalls++
    }

    override fun releaseService() = Unit
    override fun acquireDiscovery() = Unit
    override fun releaseDiscovery() = Unit
}

private class FakeDiscoveryCoordinator : com.lomo.data.share.LanShareDiscoveryCoordinator {
    private val _devices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    private val _rejectedRecordCount = MutableStateFlow(0)
    var advertisement: Pair<String, Int>? = null
    var scanning = false
    override val discoveredDevices: StateFlow<List<DiscoveredDevice>> = _devices.asStateFlow()
    override val rejectedRecordCount: StateFlow<Int> = _rejectedRecordCount.asStateFlow()
    fun rejectNextRecord() {
        _rejectedRecordCount.value += 1
    }
    override fun registerService(port: Int, deviceName: String, deviceId: String, protocolVersion: UInt): Boolean {
        advertisement = deviceName to port
        return true
    }
    override fun unregisterService() {
        advertisement = null
    }
    override fun startDiscovery(deviceId: String): Boolean {
        scanning = true
        return true
    }
    override fun stopDiscovery() {
        scanning = false
    }
}

private class FakeLanCoordinatorEngine(
    private val inboxes: ArrayDeque<LanRuntimeInbox> = ArrayDeque(),
    private val failWhenEmpty: Boolean = false,
    private val failCommits: Set<String> = emptySet(),
    private val rejectionCounts: ArrayDeque<ULong> = ArrayDeque(),
    private val rejectionDiagnostics: ArrayDeque<String?> = ArrayDeque(),
) : LanCoordinatorEngine {
    override val installedGeneration = MutableStateFlow<Long?>(1L)
    private var configured: Long? = null
    var startCalls = 0
    var stopCalls = 0
    val signedSessionIds = mutableListOf<String>()
    val committedItems = mutableListOf<String>()
    val failedItems = mutableListOf<String>()
    val networkFacts = mutableListOf<LanNetworkFacts>()
    private var waitGeneration = 0uL

    override fun configureLanIdentity(identity: LanDeviceIdentity): LanLocalIdentity {
        configured = checkNotNull(installedGeneration.value)
        return LanLocalIdentity("local-1", identity.displayName)
    }

    override fun updateLanNetworkSnapshot(snapshot: LanNetworkFacts) {
        networkFacts += snapshot
    }
    override fun updateLanDiscoverySnapshot(snapshot: LanDiscoveryFacts) = Unit
    override fun listLanDiscoveredPeers(): List<LanDiscoveredPeer> = emptyList()
    override fun startLanService(): LanServiceState {
        startCalls++
        val generation = checkNotNull(installedGeneration.value)
        check(configured == generation) { "Cannot pair without a device identity" }
        val address = networkFacts.last().candidates.single().host
        return LanServiceState(LanServicePhase.Listening, "$address:${1200 + generation}")
    }

    override fun lanProtocolLimits(): LanProtocolLimits = LanProtocolLimits(
        protocolVersion = 3u,
        pairingTtlMs = 120_000L,
        sessionTtlMs = 60_000L,
        approvalTtlMs = 900_000L,
    )

    override fun stopLanService(): LanServiceState {
        stopCalls += 1
        return LanServiceState(LanServicePhase.Stopped, null)
    }

    override suspend fun awaitLanInbox(lastGeneration: ULong, timeoutMs: ULong): LanInboxWait = when {
        inboxes.isNotEmpty() -> {
            waitGeneration += 1uL
            LanInboxWait(
                waitGeneration,
                inboxes.removeFirst(),
                rejectionCounts.removeFirstOrNull() ?: 0uL,
                rejectionDiagnostics.removeFirstOrNull(),
            )
        }

        failWhenEmpty -> error("poll failed")

        else -> kotlinx.coroutines.awaitCancellation()
    }

    override fun confirmLanSession(sessionId: String, signature: ByteArray, nowMs: Long) {
        signedSessionIds += sessionId
    }

    override fun resolveReceivedLanItem(batchId: String, itemIndex: UInt, resolution: LanReceivedItemResolution) {
        val key = "$batchId:$itemIndex"
        when (resolution) {
            is LanReceivedItemResolution.Commit -> {
                if (key in failCommits) {
                    throw IllegalStateException("store rejected the item")
                }
                committedItems += key
            }

            is LanReceivedItemResolution.Fail -> failedItems += key
        }
    }
}
