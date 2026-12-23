package com.lomo.data.engine.lan

import com.lomo.data.engine.CandidateOpenContext
import com.lomo.data.engine.CapabilityRegistry
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.local.datastore.LomoLanSharePreferencesStore
import com.lomo.data.media.WorkspaceMediaResolver
import com.lomo.data.repository.StoreInvalidationBus
import com.lomo.data.share.LanShareDiscoveryCoordinator
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeDirectorySettingsRepository
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.LanShareRuntimeState
import com.lomo.domain.model.LanShareStartupFailure
import com.lomo.domain.model.LanTrustedPeer
import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.ShareTransferErrorPolicy
import com.lomo.domain.model.ShareTransferState
import com.lomo.domain.model.StorageFilenameFormats
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.model.markdown.MarkdownAttachment
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private class PeerGuardPreferences : LomoLanSharePreferencesStore {
    override val lanShareEnabled = MutableStateFlow(false)
    override val lanShareDeviceName = MutableStateFlow<String?>("test-device")
    override suspend fun updateLanShareEnabled(enabled: Boolean) {
        lanShareEnabled.value = enabled
    }

    override suspend fun updateLanShareDeviceName(name: String?) {
        lanShareDeviceName.value = name
    }
}

/** Identity/signature stub — no Keystore in JVM tests; never exercised by the init path. */
private object PeerGuardDeviceKey : LanDeviceKey {
    override fun publicIdentity(displayName: String) =
        LanDeviceIdentity(publicKey = ByteArray(65) { 1 }, displayName = displayName)

    override fun sign(challenge: LanSigningChallenge): ByteArray = byteArrayOf(7)
}

private object PeerGuardCoordinatorEngine : LanCoordinatorEngine {
    override val installedGeneration = MutableStateFlow<Long?>(1L)

    override fun configureLanIdentity(identity: LanDeviceIdentity): LanLocalIdentity =
        LanLocalIdentity(deviceId = "self", displayName = identity.displayName)

    override fun updateLanNetworkSnapshot(snapshot: LanNetworkFacts) = Unit

    override fun updateLanDiscoverySnapshot(snapshot: LanDiscoveryFacts) = Unit

    override fun listLanDiscoveredPeers(): List<LanDiscoveredPeer> = emptyList()

    override fun startLanService(): LanServiceState = LanServiceState(LanServicePhase.Listening, "192.168.1.8:8000")

    override fun stopLanService(): LanServiceState = LanServiceState(LanServicePhase.Stopped, null)

    override fun lanProtocolLimits(): LanProtocolLimits = LanProtocolLimits(
        protocolVersion = 1u,
        pairingTtlMs = 1L,
        sessionTtlMs = 1L,
        approvalTtlMs = 1L,
    )

    override suspend fun awaitLanInbox(lastGeneration: ULong, timeoutMs: ULong): LanInboxWait = awaitCancellation()

    override fun confirmLanSession(sessionId: String, signature: ByteArray, nowMs: Long) = Unit

    override fun resolveReceivedLanItem(batchId: String, itemIndex: UInt, resolution: LanReceivedItemResolution) = Unit
}

private class PeerGuardDiscoveryCoordinator : LanShareDiscoveryCoordinator {
    override val discoveredDevices: StateFlow<List<DiscoveredDevice>> = MutableStateFlow(emptyList())
    override val rejectedRecordCount = MutableStateFlow(0)

    var visibleName: String? = null
        private set

    override fun registerService(port: Int, deviceName: String, deviceId: String, protocolVersion: UInt): Boolean {
        visibleName = deviceName
        return true
    }

    override fun unregisterService() {
        visibleName = null
    }

    var scanning = false
        private set

    override fun startDiscovery(deviceId: String): Boolean {
        scanning = true
        return true
    }

    override fun stopDiscovery() {
        scanning = false
    }
}

private object PeerGuardNetworkMonitor : LanRuntimeNetworkMonitor {
    override fun snapshot() = LanPlatformNetworkSnapshot(true, listOf(LanBindCandidate("192.168.1.8", 0u)))

    override fun start(onChanged: (LanPlatformNetworkSnapshot) -> Unit) = Unit

    override fun stop() = Unit
}

private object PeerGuardMulticastLease : LanRuntimeMulticastLease {
    override fun acquireService() = Unit

    override fun releaseService() = Unit

    override fun acquireDiscovery() = Unit

    override fun releaseDiscovery() = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
class RustLanShareServicePeerRefreshGuardTest : DataFunSpec() {
    private val preferences = PeerGuardPreferences()
    private val discovery = PeerGuardDiscoveryCoordinator()

    private fun TestScope.service(session: ManagedEngineSession): RustLanShareService {
        val lane = UnconfinedTestDispatcher(testScheduler)
        val runtime = LanRuntimeCoordinator(
            engine = PeerGuardCoordinatorEngine,
            discovery = discovery,
            deviceKey = PeerGuardDeviceKey,
            scope = backgroundScope,
            networkMonitor = PeerGuardNetworkMonitor,
            multicastLease = PeerGuardMulticastLease,
            clockMillis = { 0L },
            dispatcher = lane,
        )
        return RustLanShareService(
            context = mockk(),
            preferences = preferences,
            engine = session,
            media = WorkspaceMediaResolver({ WorkspaceMount.Opening }, mockk(), DispatcherProvider(lane)),
            runtime = runtime,
            deviceKey = PeerGuardDeviceKey,
            appScope = backgroundScope,
            dispatcherProvider = DispatcherProvider(lane),
        )
    }

    init {
        test("a paired send reports the missing photo before offering a partial memo") {
            runTest {
                val peer = DiscoveredDevice("desk-1", "Desk", "192.168.1.8", 8000)
                val content = "photo ![](images/gone.png)"
                val session = mockk<ManagedEngineSession>()
                every { session.listLanPeers() } returns LanPeerPage(
                    listOf(LanPeer(peer.deviceId, peer.name, ByteArray(65) { 3 }, 42L, false, null)),
                    1u,
                )
                every { session.renderMarkdown(content) } returns MarkdownRenderDocument(
                    sourceByteLength = content.encodeToByteArray().size.toULong(),
                    plainText = "photo",
                    tagNames = emptyList(),
                    blocks = emptyList(),
                    attachments = listOf(MarkdownAttachment("images/gone.png", MediaClass.IMAGE)),
                )
                val service = service(session)
                service.setLanShareEnabled(true)
                service.sendMemo(peer, content, 123L).isFailure shouldBe true
                service.transferState.value shouldBe ShareTransferState.Error(
                    ShareTransferErrorPolicy.missingAttachments(1),
                )
            }
        }

        test("a rename does not interrupt discovery or advertise a device with sharing turned off") {
            runTest {
                val engine = mockk<ManagedEngineSession>()
                every { engine.listLanPeers() } returns LanPeerPage(emptyList(), 0u)
                val service = service(engine)
                service.setLanShareEnabled(true)
                val viewer = service.discoveredDevices.launchIn(backgroundScope)
                runCurrent()
                service.setLanShareDeviceName("  Bookshelf  ")
                runCurrent()
                discovery.visibleName shouldBe "Bookshelf"
                discovery.scanning shouldBe true
                service.setLanShareEnabled(false)
                service.setLanShareDeviceName("Private")
                runCurrent()
                discovery.visibleName shouldBe null
                discovery.scanning shouldBe false
                service.lanShareDeviceName.value shouldBe "Private"
                viewer.cancel()
            }
        }

        test("one malformed peer advertisement is not a startup failure for the local device") {
            runTest {
                val session = mockk<ManagedEngineSession>()
                every { session.listLanPeers() } returns LanPeerPage(emptyList(), 0u)
                val service = service(session)
                val failures = mutableListOf<LanShareStartupFailure>()
                service.lanShareStartupFailures.onEach { failures.add(it) }.launchIn(backgroundScope)
                service.setLanShareEnabled(true)
                service.discoveredDevices.launchIn(backgroundScope)
                runCurrent()
                discovery.rejectedRecordCount.value = 1
                runCurrent()
                discovery.scanning shouldBe true
                service.lanShareRuntimeState.value shouldBe LanShareRuntimeState.Running
                failures.shouldBeEmpty()
            }
        }

        test("scanning is shared by active screens, stops when disabled and releases with the last screen") {
            runTest {
                val session = mockk<ManagedEngineSession>()
                every { session.listLanPeers() } returns LanPeerPage(emptyList(), 0u)
                val service = service(session)
                fun watch() = service.discoveredDevices.launchIn(backgroundScope)
                val share = watch()
                runCurrent()
                discovery.scanning shouldBe false
                preferences.updateLanShareEnabled(true)
                runCurrent()
                discovery.scanning shouldBe true
                val mirror = watch()
                runCurrent()
                share.cancel()
                runCurrent()
                discovery.scanning shouldBe true
                preferences.updateLanShareEnabled(false)
                runCurrent()
                discovery.scanning shouldBe false
                preferences.updateLanShareEnabled(true)
                runCurrent()
                discovery.scanning shouldBe true
                mirror.cancel()
                runCurrent()
                discovery.scanning shouldBe false
            }
        }

        test("given no engine adapter when the service starts then passive refresh leaves trusted peers empty") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("lan-share-no-adapter").toFile()
                try {
                    val session =
                        ManagedEngineSession(
                            candidateOpen =
                            CandidateOpenContext(
                                filesDir = filesDir,
                                openAdapter = { error("engine must never open in this scenario") },
                                sessionDateFormat =
                                {
                                    StorageFilenameFormats.DEFAULT_PATTERN
                                },
                            ),
                            capabilityRegistry = CapabilityRegistry(),
                            directorySettingsRepository = FakeDirectorySettingsRepository(),
                            appScope = backgroundScope,
                            invalidation = StoreInvalidationBus(),
                        )
                    val service = service(session)

                    advanceUntilIdle()

                    service.trustedPeers.value.shouldBeEmpty()
                    service.incomingBatches.value.shouldBeEmpty()
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given an active engine adapter when the service starts then trusted peers project the engine page") {
            runTest {
                val session = mockk<ManagedEngineSession>()
                every { session.listLanPeers() } returns
                    LanPeerPage(
                        peers =
                        listOf(
                            LanPeer(
                                deviceId = "desk-1",
                                displayName = "Desk",
                                publicKey = ByteArray(65) { 3 },
                                pairedAtMs = 42L,
                                revoked = false,
                                revokedAtMs = null,
                            ),
                            LanPeer(
                                deviceId = "revoked-1",
                                displayName = "Old",
                                publicKey = ByteArray(65) { 4 },
                                pairedAtMs = 7L,
                                revoked = true,
                                revokedAtMs = 9L,
                            ),
                        ),
                        total = 2u,
                    )
                val service = service(session)

                advanceUntilIdle()

                service.trustedPeers.value shouldBe
                    listOf(LanTrustedPeer("desk-1", "Desk", 42L))
            }
        }
    }
}
