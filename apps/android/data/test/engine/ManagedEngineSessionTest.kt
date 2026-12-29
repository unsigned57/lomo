package com.lomo.data.engine

import com.lomo.data.engine.lan.LanBatchPreview
import com.lomo.data.engine.lan.LanBatchRecovery
import com.lomo.data.engine.lan.LanBindCandidate
import com.lomo.data.engine.lan.LanChunkSend
import com.lomo.data.engine.lan.LanInboxWait
import com.lomo.data.engine.lan.LanNetworkFacts
import com.lomo.data.engine.lan.LanPeerPage
import com.lomo.data.engine.lan.LanPendingBatch
import com.lomo.data.engine.lan.LanReceivedBatchDecision
import com.lomo.data.engine.lan.LanReceivedBatchDrive
import com.lomo.data.engine.lan.LanReceivedItemRecovery
import com.lomo.data.engine.lan.LanRuntimeInbox
import com.lomo.data.engine.lan.LanSendItemPlan
import com.lomo.data.engine.lan.LanServicePhase
import com.lomo.data.engine.lan.LanServiceState
import com.lomo.data.engine.lan.LanSessionChallenge
import com.lomo.data.engine.store.StoreCommit
import com.lomo.data.engine.store.StoreInvalidationScope
import com.lomo.data.repository.StoreInvalidationBus
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeDirectorySettingsRepository
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageFilenameFormats
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.model.permitsReadsAt
import com.lomo.domain.model.permitsWrites
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ManagedEngineSessionTest : DataFunSpec() {
    init {
        test("given a bootstrap inbox wait when the first root activates then retirement wakes the observer") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("workspace-inbox-retire").toFile()
                val root = kotlin.io.path.createTempDirectory("workspace-inbox-root").toFile()
                val entered = CountDownLatch(1)
                val wake = CountDownLatch(1)
                val bootstrap = SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                bootstrap.inboxCheckpoint = {
                    entered.countDown()
                    check(wake.await(5, TimeUnit.SECONDS))
                }
                bootstrap.closeCheckpoint = { wake.countDown() }
                val session = engineSession(
                    filesDir,
                    engineDispatcher = UnconfinedTestDispatcher(testScheduler),
                ) { request ->
                    if (request.workspace == null) {
                        bootstrap
                    } else {
                        readyPort()
                    }
                }
                val workers = Executors.newFixedThreadPool(2)
                try {
                    session.requestEngineStart()
                    val reader = workers.submit { session.awaitLanInbox(0uL, 30_000uL) }
                    check(entered.await(2, TimeUnit.SECONDS))
                    val activation = workers.submit {
                        kotlinx.coroutines.runBlocking {
                            session.activateWorkspace(
                                StorageLocation(root.path),
                                mediaChange = null,
                            )
                        }
                    }
                    activation.get(1, TimeUnit.SECONDS)
                    reader.get(1, TimeUnit.SECONDS)
                    session.mount.value.location shouldBe StorageLocation(root.path)
                    session.mount.value.admitsProjectionReads shouldBe true
                    bootstrap.portCloseCount shouldBe 1
                } finally {
                    wake.countDown()
                    workers.shutdown()
                    check(workers.awaitTermination(5, TimeUnit.SECONDS))
                    session.close()
                    filesDir.deleteRecursively()
                    root.deleteRecursively()
                }
            }
        }
        test("given a ready session when rendering then Markdown output is available") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-render-boundary").toFile()
                try {
                    val port =
                        readyPort()
                    val session = engineSession(filesDir) { port }

                    session.requestEngineStart()

                    val repository: MarkdownWorkspaceRepository = session
                    repository.renderMarkdown("hello").plainText shouldBe "rendered:hello"
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given an awaiting workspace when text renders then the installed engine needs no workspace authority") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-render-awaiting").toFile()
                val port = SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                val session = engineSession(filesDir) { port }
                try {
                    session.requestEngineStart()
                    session.renderMarkdown(
                        "draft before workspace",
                    ).plainText shouldBe "rendered:draft before workspace"
                    session.workspaceAuthority.value shouldBe null
                    shouldThrow<IllegalStateException> { session.sessionListTasks() }.message shouldBe
                        "Workspace projection does not permit this operation"
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given no root when session starts then readiness is AwaitingWorkspaceSelection") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine").toFile()
                try {
                    val opens = mutableListOf<NativeEngineOpenRequest>()
                    val session = engineSession(filesDir) { request ->
                        opens += request
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    }

                    session.requestEngineStart()

                    session.readiness.value shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    opens.single().workspace shouldBe null
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test(
            "given an owned process when the session is constructed then native opens only after an explicit start request",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-opening").toFile()
                try {
                    val opens = mutableListOf<NativeEngineOpenRequest>()
                    val session = engineSession(
                        filesDir,
                        appScope = backgroundScope + StandardTestDispatcher(testScheduler),
                    ) { request ->
                        opens += request
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    }

                    session.readiness.value shouldBe EngineReadiness.Opening
                    opens shouldBe emptyList()

                    advanceUntilIdle()

                    // Construction and graph resolution alone never mount the vault.
                    session.readiness.value shouldBe EngineReadiness.Opening
                    opens shouldBe emptyList()

                    session.requestEngineStart() shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    opens.single().workspace shouldBe null
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given repeated explicit start requests then the engine opens exactly once") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-start-once").toFile()
                try {
                    val opens = mutableListOf<NativeEngineOpenRequest>()
                    val session = engineSession(
                        filesDir,
                        appScope = backgroundScope + StandardTestDispatcher(testScheduler),
                    ) { request ->
                        opens += request
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    }

                    session.requestEngineStart() shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    session.requestEngineStart() shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    advanceUntilIdle()

                    opens.size shouldBe 1
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given a projection-only process when the session is constructed then no native engine is opened") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-projection-only").toFile()
                try {
                    val opens = mutableListOf<NativeEngineOpenRequest>()
                    val session = engineSession(
                        filesDir,
                        appScope = backgroundScope + StandardTestDispatcher(testScheduler),
                        ownsNativeEngine = WorkspaceProcessDuty.PROJECTION_ONLY,
                    ) { request ->
                        opens += request
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    }

                    session.requestEngineStart()

                    advanceUntilIdle()

                    session.readiness.value shouldBe EngineReadiness.Opening
                    opens shouldBe emptyList()
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given a persisted Direct root when cold restore completes then bootstrap is never opened") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-one-engine").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-one-engine").toFile()
                try {
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, StorageLocation(workspace.absolutePath))
                    val opens = mutableListOf<NativeEngineOpenRequest>()
                    val registry = CapabilityRegistry()
                    val session = engineSession(
                        filesDir,
                        registry = registry,
                        settings = settings,
                        appScope = backgroundScope + StandardTestDispatcher(testScheduler),
                    ) { request ->
                        opens += request
                        val snapshot =
                            if (request.workspace == null) {
                                NativeEngineSnapshot.AwaitingWorkspaceSelection
                            } else {
                                NativeEngineSnapshot.Ready(coreRevision = 4uL, eventSequence = 6uL)
                            }
                        SessionFakeNativeEnginePort(snapshot)
                    }

                    session.readiness.value shouldBe EngineReadiness.Opening
                    opens shouldBe emptyList()

                    session.requestEngineStart() shouldBe EngineReadiness.Ready

                    session.activeWorkspaceLocation.value shouldBe StorageLocation(workspace.absolutePath)
                    val direct = opens.single().workspace.shouldBeInstanceOf<NativeWorkspaceSelection.Direct>()
                    registry
                        .resolve(direct.capabilityToken)
                        .shouldBeInstanceOf<DirectCapabilityGrant>()
                        .canonicalRoot shouldBe workspace.canonicalFile
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given cold restore publishes Ready when readiness emits then mount and sibling flows already reflect the committed workspace",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-atomic-mount").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-atomic-mount").toFile()
                try {
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, StorageLocation(workspace.absolutePath))
                    val sessionDispatcher = StandardTestDispatcher(testScheduler)
                    val inlineDispatcher =
                        object : CoroutineDispatcher() {
                            override fun dispatch(context: CoroutineContext, block: Runnable) {
                                block.run()
                            }
                        }
                    val session = engineSession(
                        filesDir,
                        settings = settings,
                        appScope = backgroundScope + sessionDispatcher,
                        engineDispatcher = sessionDispatcher,
                    ) { request ->
                        val snapshot =
                            if (request.workspace == null) {
                                NativeEngineSnapshot.AwaitingWorkspaceSelection
                            } else {
                                NativeEngineSnapshot.Ready(coreRevision = 4uL, eventSequence = 6uL)
                            }
                        SessionFakeNativeEnginePort(snapshot)
                    }

                    var observedReady = false
                    var observedLocation: StorageLocation? = null
                    var observedAuthority: WorkspaceAuthority? = null
                    var observedFreshness: ProjectionFreshness? = null
                    var observedMount: WorkspaceMount? = null
                    val collector =
                        backgroundScope.launch(inlineDispatcher) {
                            session.readiness.collect { readiness ->
                                if (readiness is EngineReadiness.Ready && !observedReady) {
                                    observedReady = true
                                    observedLocation = session.activeWorkspaceLocation.value
                                    observedAuthority = session.workspaceAuthority.value
                                    observedFreshness = session.projectionFreshness.value
                                    observedMount = session.mount.value
                                }
                            }
                        }

                    session.requestEngineStart() shouldBe EngineReadiness.Ready

                    observedReady shouldBe true
                    observedLocation shouldBe StorageLocation(workspace.absolutePath)
                    val authority = observedAuthority.shouldNotBeNull()
                    observedFreshness.shouldBeInstanceOf<ProjectionFreshness.Verified>()
                    val mount = observedMount.shouldNotBeNull()
                    mount.readiness shouldBe EngineReadiness.Ready
                    mount.location shouldBe StorageLocation(workspace.absolutePath)
                    mount.authority shouldBe authority
                    mount.freshness shouldBe observedFreshness
                    collector.cancel()
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test("given no workspace when LAN starts then the bootstrap engine owns the listener") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-lan-bootstrap").toFile()
                try {
                    val port =
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    val session = engineSession(filesDir) { port }

                    session.requestEngineStart()

                    session.updateLanNetworkSnapshot(
                        LanNetworkFacts(
                            revision = 1uL,
                            localNetworkPermissionGranted = true,
                            candidates = listOf(LanBindCandidate(host = "127.0.0.1", port = 0u)),
                        ),
                    )
                    session.startLanService() shouldBe
                        LanServiceState(
                            phase = LanServicePhase.Listening,
                            listenAddress = "127.0.0.1:43123",
                        )
                    session.readiness.value shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given no workspace when a LAN session begins then the bootstrap engine owns it") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-lan-session").toFile()
                try {
                    val port =
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    val session = engineSession(filesDir) { port }

                    session.requestEngineStart()

                    val challenge = session.beginLanSession("a".repeat(64), 1_000, 60_000)

                    challenge shouldBe port.sessionChallenge
                    session.awaitLanInbox(lastGeneration = 0uL, timeoutMs = 0uL).inbox shouldBe
                        port.runtimeInbox
                    session.readiness.value shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given Ready workspace when a LAN batch is prepared then the active engine owns it") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-lan-batch").toFile()
                try {
                    val port =
                        SessionFakeNativeEnginePort(
                            NativeEngineSnapshot.Ready(coreRevision = 8uL, eventSequence = 13uL),
                        )
                    val session = engineSession(filesDir) { port }

                    session.requestEngineStart()
                    val item =
                        LanSendItemPlan(
                            timestampMs = 1_700_000_000_000,
                            contentDigest = "0".repeat(64),
                            contentBytes = 4uL,
                            title = "Preview",
                            attachments = emptyList(),
                        )

                    session.prepareLanBatch("b".repeat(32), "batch-managed", listOf(item))

                    port.preparedLanBatchId shouldBe "batch-managed"
                    session.lanUnconfirmedBatchChunks("batch-managed", 0u, 65_535u) shouldBe
                        listOf(0u)
                    session.sendLanBatchChunks(
                        listOf(
                            LanChunkSend(
                                "b".repeat(32),
                                "batch-managed",
                                0u,
                                65_535u,
                                0u,
                                byteArrayOf(1, 2, 3, 4),
                            ),
                        ),
                    )
                    port.sentLanChunk shouldBe byteArrayOf(1, 2, 3, 4)
                    session.commitReceivedLanItem("batch-managed", 0u, 1_500).memoId shouldBe "memo-received"
                    port.committedLanBatchId shouldBe "batch-managed"
                    port.committedLanItemIndex shouldBe 0u
                    session.rejectLanBatch("b".repeat(32), "batch-managed", 2_000)
                    port.rejectedLanBatchId shouldBe "batch-managed"
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given bootstrap acquisition failure when session starts then Recovery remains available") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-bootstrap-fail").toFile()
                try {
                    val session = engineSession(filesDir) { error("native library unavailable") }

                    session.requestEngineStart()

                    val recovery =
                        session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    recovery.code shouldBe "workspace_open_failed"
                    recovery.diagnostic shouldContain "native library unavailable"
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given typed native acquisition failure when session starts then structured recovery is preserved") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-typed-open-fail").toFile()
                try {
                    val nativeFailure =
                        com.lomo.nativebridge.EngineError.Failure(
                            com.lomo.nativebridge.EngineFailure(
                                category = "permission",
                                code = "saf_grant_revoked",
                                retryDisposition = "after_user_action",
                                operationId = null,
                                jobId = null,
                                diagnostic = "Persisted tree grant is no longer writable",
                            ),
                        )
                    val session = engineSession(filesDir) { throw nativeFailure }

                    session.requestEngineStart()

                    val recovery =
                        session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    recovery.category shouldBe EngineFailureCategory.PERMISSION
                    recovery.code shouldBe "saf_grant_revoked"
                    recovery.retryDisposition shouldBe EngineRetryDisposition.AFTER_USER_ACTION
                    recovery.diagnostic shouldBe "Persisted tree grant is no longer writable"
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given SQLite recovery when derived index is rebuilt then the same workspace reopens Ready") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-recovery-rebuild").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-recovery-rebuild").toFile()
                try {
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, StorageLocation(workspace.absolutePath))
                    var rebuilt = false
                    val workspacePorts = mutableListOf<SessionFakeNativeEnginePort>()
                    val session = engineSession(filesDir, settings = settings) { request ->
                        val port =
                            if (request.workspace == null) {
                                SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                            } else if (rebuilt) {
                                SessionFakeNativeEnginePort(
                                    NativeEngineSnapshot.Ready(
                                        coreRevision = 3uL,
                                        eventSequence = 5uL,
                                    ),
                                )
                            } else {
                                SessionFakeNativeEnginePort(
                                    NativeEngineSnapshot.ReadOnlyRecovery(
                                        EngineFailureSnapshot(
                                            category = "corruption",
                                            code = "sqlite_integrity_failed",
                                            retryDisposition = "after_user_action",
                                            diagnostic = "PRAGMA quick_check did not return ok",
                                        ),
                                    ),
                                ).also { recoveryPort ->
                                    recoveryPort.onRebuild = { rebuilt = true }
                                }
                            }
                        if (request.workspace != null) workspacePorts += port
                        port
                    }

                    session.requestEngineStart()
                    advanceUntilIdle()
                    session.readiness.value
                        .shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                        .code shouldBe "sqlite_integrity_failed"

                    val result = session.rebuildDerivedIndex()

                    result.memosIndexed shouldBe 2uL
                    workspacePorts.sumOf { it.rebuildCount } shouldBe 1
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    session.activeWorkspaceLocation.value shouldBe StorageLocation(workspace.absolutePath)
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test("given SQLite recovery when the repair adapter close fails then the failure escalates without promotion") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-rebuild-close").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-rebuild-close").toFile()
                try {
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, StorageLocation(workspace.absolutePath))
                    var rebuilt = false
                    var armCloseFailure = false
                    val recoveryPorts = mutableListOf<SessionFakeNativeEnginePort>()
                    val session = engineSession(filesDir, settings = settings) { request ->
                        val port =
                            if (request.workspace == null) {
                                SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                            } else if (rebuilt) {
                                SessionFakeNativeEnginePort(
                                    NativeEngineSnapshot.Ready(
                                        coreRevision = 3uL,
                                        eventSequence = 5uL,
                                    ),
                                )
                            } else {
                                SessionFakeNativeEnginePort(
                                    NativeEngineSnapshot.ReadOnlyRecovery(
                                        EngineFailureSnapshot(
                                            category = "corruption",
                                            code = "sqlite_integrity_failed",
                                            retryDisposition = "after_user_action",
                                            diagnostic = "PRAGMA quick_check did not return ok",
                                        ),
                                    ),
                                ).also { recoveryPort ->
                                    recoveryPort.onRebuild = { rebuilt = true }
                                    if (armCloseFailure) {
                                        recoveryPort.closeFailure =
                                            IllegalStateException("repair close refused")
                                    }
                                    recoveryPorts += recoveryPort
                                }
                            }
                        port
                    }

                    session.requestEngineStart()
                    advanceUntilIdle()
                    session.readiness.value
                        .shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()

                    armCloseFailure = true
                    val thrown = shouldThrow<IllegalStateException> { session.rebuildDerivedIndex() }

                    thrown.message shouldBe "repair close refused"
                    // The repair port rebuilt, was closed, and its close failure escalated as the
                    // primary error; the workspace candidate is never promoted.
                    recoveryPorts.last().rebuildCount shouldBe 1
                    recoveryPorts.last().portCloseCount shouldBe 1
                    session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test("given direct root when activate succeeds then Ready is published and previous closes") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-ready").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-direct").toFile()
                try {
                    val closedPorts = mutableListOf<SessionFakeNativeEnginePort>()
                    lateinit var session: ManagedEngineSession
                    session = engineSession(filesDir) { request ->
                        val snapshot =
                            if (request.workspace == null) {
                                NativeEngineSnapshot.AwaitingWorkspaceSelection
                            } else {
                                session.mount.value shouldBe WorkspaceMount.Opening
                                NativeEngineSnapshot.Ready(coreRevision = 0uL, eventSequence = 3uL)
                            }
                        val port = SessionFakeNativeEnginePort(snapshot)
                        closedPorts += port
                        port
                    }

                    session.requestEngineStart()

                    session.activateWorkspace(StorageLocation(workspace.absolutePath), mediaChange = null)

                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    // Bootstrap adapter closed after activate installed the candidate.
                    closedPorts.first().portCloseCount shouldBe 1
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given a configured storage filename format when a workspace activates then the open request carries the token verbatim",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-date-format").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-date-format").toFile()
                try {
                    val openedDateFormats = mutableListOf<String?>()
                    val session = engineSession(filesDir, dateFormat = "MM-dd-yyyy") { request ->
                        openedDateFormats += request.dateFormat
                        val snapshot =
                            if (request.workspace == null) {
                                NativeEngineSnapshot.AwaitingWorkspaceSelection
                            } else {
                                NativeEngineSnapshot.Ready(coreRevision = 0uL, eventSequence = 1uL)
                            }
                        SessionFakeNativeEnginePort(snapshot)
                    }

                    session.requestEngineStart()
                    session.activateWorkspace(StorageLocation(workspace.absolutePath), mediaChange = null)

                    // Bootstrap open carries no token (no session is opened); the workspace
                    // candidate carries the configured token verbatim.
                    openedDateFormats shouldBe listOf(null, "MM-dd-yyyy")
                    session.readiness.value shouldBe EngineReadiness.Ready
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given a caller on another dispatcher when a workspace activates then candidate open runs on the engine lane",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-lane").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-lane").toFile()
                val engineLane =
                    Executors
                        .newSingleThreadExecutor { runnable -> Thread(runnable, "lomo-engine-lane") }
                        .asCoroutineDispatcher()
                val callerLane =
                    Executors
                        .newSingleThreadExecutor { runnable -> Thread(runnable, "caller-lane") }
                        .asCoroutineDispatcher()
                try {
                    val openThreads = mutableListOf<String>()
                    val session = engineSession(filesDir, engineDispatcher = engineLane) { request ->
                        if (request.workspace != null) {
                            openThreads += Thread.currentThread().name
                        }
                        SessionFakeNativeEnginePort(
                            NativeEngineSnapshot.Ready(coreRevision = 0uL, eventSequence = 1uL),
                        )
                    }

                    withContext(callerLane) {
                        session.activateWorkspace(StorageLocation(workspace.absolutePath), mediaChange = null)
                    }

                    // A native open issues blocking JNI + SAF binder callbacks; it must never
                    // inherit the caller's dispatcher (Dispatchers.Main in production).
                    openThreads shouldBe listOf("lomo-engine-lane")
                    session.readiness.value shouldBe EngineReadiness.Ready
                    session.close()
                } finally {
                    callerLane.close()
                    engineLane.close()
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given a caller on another dispatcher when foreground resnapshot is requested then the state read runs on the engine lane",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-resnapshot-lane").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-resnapshot-lane").toFile()
                val engineLane =
                    Executors
                        .newSingleThreadExecutor { runnable -> Thread(runnable, "lomo-engine-lane") }
                        .asCoroutineDispatcher()
                val callerLane =
                    Executors
                        .newSingleThreadExecutor { runnable -> Thread(runnable, "caller-lane") }
                        .asCoroutineDispatcher()
                try {
                    val ports = mutableListOf<SessionFakeNativeEnginePort>()
                    val session = engineSession(filesDir, engineDispatcher = engineLane) { request ->
                        val port =
                            SessionFakeNativeEnginePort(
                                if (request.workspace == null) {
                                    NativeEngineSnapshot.AwaitingWorkspaceSelection
                                } else {
                                    NativeEngineSnapshot.Ready(coreRevision = 0uL, eventSequence = 1uL)
                                },
                            )
                        ports += port
                        port
                    }
                    session.activateWorkspace(StorageLocation(workspace.absolutePath), mediaChange = null)
                    val active = ports.last()
                    active.stateReadThreads.clear()

                    withContext(callerLane) { session.resnapshot() }

                    active.stateReadThreads shouldBe listOf("lomo-engine-lane")
                    session.readiness.value shouldBe EngineReadiness.Ready
                    session.close()
                } finally {
                    callerLane.close()
                    engineLane.close()
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test("given a high-water publication when a lower-water workspace activates then the next commit publishes") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-reanchor").toFile()
                val firstRoot = kotlin.io.path.createTempDirectory("ws-high").toFile()
                val secondRoot = kotlin.io.path.createTempDirectory("ws-low").toFile()
                try {
                    val bus = StoreInvalidationBus()
                    bus.publish(
                        StoreCommit(
                            coreRevision = 10,
                            eventSequence = 10,
                            scopes = listOf(StoreInvalidationScope.MemoList),
                            idempotentReplay = false,
                        ),
                    )
                    var remainingHighWater = 10uL
                    val session = engineSession(filesDir, invalidation = bus) { request ->
                        val snapshot =
                            if (request.workspace == null) {
                                NativeEngineSnapshot.AwaitingWorkspaceSelection
                            } else {
                                NativeEngineSnapshot.Ready(coreRevision = 0uL, eventSequence = 1uL)
                            }
                        val port =
                            SessionFakeNativeEnginePort(snapshot).apply {
                                if (request.workspace != null) {
                                    projectionHighWaterRevision = remainingHighWater
                                    remainingHighWater = 3uL
                                }
                            }
                        port
                    }

                    session.requestEngineStart()

                    session.activateWorkspace(StorageLocation(firstRoot.absolutePath), mediaChange = null)
                    session.activateWorkspace(StorageLocation(secondRoot.absolutePath), mediaChange = null)
                    bus.publish(
                        StoreCommit(
                            coreRevision = 4,
                            eventSequence = 4,
                            scopes = listOf(StoreInvalidationScope.MemoList),
                            idempotentReplay = false,
                        ),
                    )

                    bus.publications.value.coreRevision shouldBe 4
                    bus.publications.value.eventSequence shouldBe 4
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    firstRoot.deleteRecursively()
                    secondRoot.deleteRecursively()
                }
            }
        }

        for (alias in listOf(false, true)) {
            test(
                "given a mounted workspace in recovery when its ${if (alias) "canonical alias" else "original path"} is retried then the owner retires before reacquisition",
            ) {
                runTest {
                    val filesDir = kotlin.io.path.createTempDirectory("same-root-retry").toFile()
                    val workspace = kotlin.io.path.createTempDirectory("same-root-workspace").toFile()
                    val ports = mutableListOf<SessionFakeNativeEnginePort>()
                    try {
                        val session = engineSession(filesDir) { request ->
                            if (request.workspace != null && ports.isNotEmpty()) {
                                check(
                                    ports.last().portCloseCount == 1,
                                ) { "workspace session lock is still held" }
                            }
                            val port = readyPort()
                            ports += port
                            port
                        }
                        val location = StorageLocation(workspace.absolutePath)
                        session.activateWorkspace(location, mediaChange = null)
                        ports.single().snapshot = NativeEngineSnapshot.ReadOnlyRecovery(
                            EngineFailureSnapshot(
                                "internal",
                                "engine_state_unavailable",
                                "after_user_action",
                                "state read failed",
                            ),
                        )
                        session.resnapshot()
                        val retry = if (alias) StorageLocation(workspace.resolve(".").path) else location
                        session.activateWorkspace(retry, mediaChange = null)
                        session.readiness.value shouldBe EngineReadiness.Ready
                        session.activeWorkspaceLocation.value shouldBe retry
                        ports.first().portCloseCount shouldBe 1
                        ports.last().portCloseCount shouldBe 0
                        session.close()
                    } finally {
                        filesDir.deleteRecursively()
                        workspace.deleteRecursively()
                    }
                }
            }
        }

        test("given an active adapter boundary recovery when resnapshot runs then workspace authority is cleared") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-boundary-recovery").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-boundary-recovery").toFile()
                try {
                    val ports = mutableListOf<SessionFakeNativeEnginePort>()
                    val session = engineSession(filesDir) { request ->
                        val port =
                            SessionFakeNativeEnginePort(
                                if (request.workspace == null) {
                                    NativeEngineSnapshot.AwaitingWorkspaceSelection
                                } else {
                                    NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL)
                                },
                            )
                        ports += port
                        port
                    }

                    session.requestEngineStart()
                    session.activateWorkspace(StorageLocation(workspace.absolutePath), mediaChange = null)
                    checkNotNull(session.workspaceAuthority.value)

                    ports.last().snapshot = NativeEngineSnapshot.ReadOnlyRecovery(
                        EngineFailureSnapshot(
                            category = "internal",
                            code = "engine_state_unavailable",
                            retryDisposition = "after_user_action",
                            diagnostic = "state read failed",
                        ),
                    )
                    session.resnapshot()

                    session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    session.workspaceAuthority.value shouldBe null
                    session.renderMarkdown("in-flight preview").plainText shouldBe "rendered:in-flight preview"
                    shouldThrow<IllegalStateException> { session.sessionListTasks() }.message shouldBe
                        "Workspace projection does not permit this operation"
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test("given open throws when activate fails then previous readiness remains") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-fail").toFile()
                val candidate = kotlin.io.path.createTempDirectory("managed-engine-fail-candidate").toFile()
                try {
                    var openCount = 0
                    val session = engineSession(filesDir) { request ->
                        openCount += 1
                        if (request.workspace != null) {
                            error("native open refused")
                        }
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    }

                    session.requestEngineStart()

                    val error =
                        shouldThrow<IllegalStateException> {
                            session.activateWorkspace(StorageLocation(candidate.absolutePath), mediaChange = null)
                        }
                    error.message shouldBe "native open refused"
                    session.readiness.value shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    openCount shouldBe 2 // bootstrap + failed candidate
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    candidate.deleteRecursively()
                }
            }
        }

        test("given content uri when activate runs then SAF token is registered") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf").toFile()
                try {
                    val registry = CapabilityRegistry()
                    var observed: NativeWorkspaceSelection? = null
                    val session = engineSession(filesDir, registry = registry) { request ->
                        observed = request.workspace
                        defaultPort(request)
                    }

                    session.requestEngineStart()

                    val treeUri = "content://com.lomo.documents/tree/primary%3ALomo"
                    session.activateWorkspace(StorageLocation(treeUri), mediaChange = null)

                    val saf = observed.shouldBeInstanceOf<NativeWorkspaceSelection.Saf>()
                    registry.resolve(
                        saf.capabilityToken,
                    ).shouldBeInstanceOf<SafCapabilityGrant>().treeUri shouldBe treeUri
                    saf.stableWorkspaceId shouldBe SafWorkspaceIdentity.fromTreeUri(treeUri)
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test(
            "given an empty SAF projection when activation completes then authority is verified without a second scan",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-slow-switch").toFile()
                val tree = StorageLocation("content://com.lomo.documents/tree/primary%3ASlow")
                val settings = FakeDirectorySettingsRepository()
                val candidate =
                    readyPort().apply {
                        projectionHighWaterRevision = 0uL
                    }
                val session = engineSession(filesDir, settings = settings) { request ->
                    if (request.workspace == null) {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    } else {
                        candidate
                    }
                }

                session.requestEngineStart()
                try {
                    session.activateWorkspace(tree, mediaChange = null)

                    session.activeWorkspaceLocation.value shouldBe tree
                    session.workspaceAuthority.value?.workspaceId shouldBe SafWorkspaceIdentity.fromTreeUri(
                        tree.raw,
                    ).value
                    session.projectionFreshness.value shouldBe ProjectionFreshness.Verified(0uL)
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given an active SAF workspace when another workspace activates then the next generation is not blocked") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-next-switch").toFile()
                val nextRoot = kotlin.io.path.createTempDirectory("managed-engine-next-root").toFile()
                val firstCandidate =
                    SessionFakeNativeEnginePort(NativeEngineSnapshot.Ready(1uL, 1uL)).apply {
                    }
                var openCount = 0
                val session = engineSession(filesDir) { request ->
                    openCount += 1
                    when (openCount) {
                        1 -> SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                        2 -> firstCandidate
                        else -> SessionFakeNativeEnginePort(NativeEngineSnapshot.Ready(2uL, 2uL))
                    }
                }

                session.requestEngineStart()
                try {
                    session.activateWorkspace(
                        StorageLocation("content://com.lomo.documents/tree/primary%3ABlocked"),
                        mediaChange = null,
                    )
                    session.activateWorkspace(StorageLocation(nextRoot.absolutePath), mediaChange = null)
                    session.activeWorkspaceLocation.value shouldBe StorageLocation(nextRoot.absolutePath)
                    firstCandidate.portCloseCount shouldBe 1
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                    nextRoot.deleteRecursively()
                }
            }
        }

        test("given a Ready workspace when another activates then mount never publishes mixed Ready facts") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-atomic-mount").toFile()
                val firstRoot = kotlin.io.path.createTempDirectory("managed-engine-first-root").toFile()
                val nextRoot = kotlin.io.path.createTempDirectory("managed-engine-next-root").toFile()
                var openCount = 0
                val session = engineSession(filesDir) { request ->
                    openCount += 1
                    when (openCount) {
                        1 -> SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                        2 -> SessionFakeNativeEnginePort(NativeEngineSnapshot.Ready(1uL, 1uL))
                        else -> SessionFakeNativeEnginePort(NativeEngineSnapshot.Ready(2uL, 2uL))
                    }
                }

                session.requestEngineStart()
                val mounts = mutableListOf<WorkspaceMount>()
                val collector =
                    launch(UnconfinedTestDispatcher(testScheduler)) {
                        session.mount.collect { mounts += it }
                    }
                try {
                    session.activateWorkspace(StorageLocation(firstRoot.absolutePath), mediaChange = null)
                    session.activateWorkspace(StorageLocation(nextRoot.absolutePath), mediaChange = null)
                    collector.cancel()
                    check(mounts.any { mount -> mount.readiness is EngineReadiness.Ready }) {
                        "Collector observed no Ready mount; publication was not collected"
                    }

                    mounts
                        .filter { mount -> mount.readiness is EngineReadiness.Ready }
                        .forEach { mount ->
                            val authority =
                                checkNotNull(mount.authority) {
                                    "Ready mount published without workspace authority: $mount"
                                }
                            checkNotNull(mount.location) {
                                "Ready mount published without workspace location: $mount"
                            }
                            when (val freshness = mount.freshness) {
                                is ProjectionFreshness.Verified ->
                                    freshness.revision shouldBe authority.projectionRevision

                                is ProjectionFreshness.Revalidating ->
                                    freshness.lastVerifiedRevision shouldBe authority.projectionRevision

                                ProjectionFreshness.Unavailable, is ProjectionFreshness.Retained ->
                                    error("Ready mount published unreadable freshness: $mount")
                            }
                        }
                } finally {
                    collector.cancel()
                    session.close()
                    filesDir.deleteRecursively()
                    firstRoot.deleteRecursively()
                    nextRoot.deleteRecursively()
                }
            }
        }

        test(
            "given a verified workspace when another activates then Revalidating is published before the new Verified",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-revalidating").toFile()
                val firstRoot = kotlin.io.path.createTempDirectory("managed-engine-revalidating-first").toFile()
                val nextRoot = kotlin.io.path.createTempDirectory("managed-engine-revalidating-next").toFile()
                var openCount = 0
                val session = engineSession(filesDir) { request ->
                    openCount += 1
                    when (openCount) {
                        1 -> SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                        2 -> SessionFakeNativeEnginePort(NativeEngineSnapshot.Ready(1uL, 1uL))
                        else -> SessionFakeNativeEnginePort(NativeEngineSnapshot.Ready(2uL, 2uL))
                    }
                }

                session.requestEngineStart()
                val mounts = mutableListOf<WorkspaceMount>()
                val collector =
                    launch(UnconfinedTestDispatcher(testScheduler)) {
                        session.mount.collect { mounts += it }
                    }
                try {
                    session.activateWorkspace(StorageLocation(firstRoot.absolutePath), mediaChange = null)
                    val firstRevision = checkNotNull(session.workspaceAuthority.value).projectionRevision
                    mounts.clear()
                    session.activateWorkspace(StorageLocation(nextRoot.absolutePath), mediaChange = null)
                    collector.cancel()
                    val revalidating =
                        mounts.map { mount -> mount.freshness }.filterIsInstance<ProjectionFreshness.Revalidating>()
                    revalidating.any { freshness -> freshness.lastVerifiedRevision == firstRevision } shouldBe true
                    session.projectionFreshness.value.shouldBeInstanceOf<ProjectionFreshness.Verified>()
                } finally {
                    collector.cancel()
                    session.close()
                    filesDir.deleteRecursively()
                    firstRoot.deleteRecursively()
                    nextRoot.deleteRecursively()
                }
            }
        }

        test(
            "given a concurrent collector when re-activation commits then the new authority never carries the previous projection revision",
        ) {
            runTest {
                // P-27 contract: the mount is a single coherent publication — a collector racing
                // the second open cannot observe the old projection (revision 1) as the new
                // session's ready projection. The receipt revision travels with the open result,
                // so generation 2 can only ever publish Verified(2).
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-no-torn-mount").toFile()
                val firstRoot = kotlin.io.path.createTempDirectory("managed-engine-no-torn-first").toFile()
                val nextRoot = kotlin.io.path.createTempDirectory("managed-engine-no-torn-next").toFile()
                var openCount = 0
                val session = engineSession(filesDir) { request ->
                    openCount += 1
                    when (openCount) {
                        1 -> SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)

                        2 ->
                            SessionFakeNativeEnginePort(
                                NativeEngineSnapshot.Ready(1uL, 1uL),
                            ).apply {
                                projectionHighWaterRevision = 1uL
                            }

                        else ->
                            SessionFakeNativeEnginePort(
                                NativeEngineSnapshot.Ready(2uL, 2uL),
                            ).apply {
                                projectionHighWaterRevision = 2uL
                            }
                    }
                }

                session.requestEngineStart()
                val mounts = mutableListOf<WorkspaceMount>()
                val collector =
                    launch(UnconfinedTestDispatcher(testScheduler)) {
                        session.mount.collect { mounts += it }
                    }
                try {
                    session.activateWorkspace(StorageLocation(firstRoot.absolutePath), mediaChange = null)
                    session.activateWorkspace(StorageLocation(nextRoot.absolutePath), mediaChange = null)
                    collector.cancel()

                    mounts
                        .filter { mount -> mount.authority != null }
                        .forEach { mount ->
                            val authority = checkNotNull(mount.authority)
                            when (authority.generation) {
                                1L -> {
                                    authority.projectionRevision shouldBe 1uL
                                    mount.freshness.permitsReadsAt(1uL) shouldBe true
                                }

                                2L -> {
                                    // The torn-read contract: a generation-2 authority is
                                    // only ever published beside its own open-receipt
                                    // revision — never the previous session's clock.
                                    authority.projectionRevision shouldBe 2uL
                                    mount.freshness shouldBe ProjectionFreshness.Verified(2uL)
                                    mount.freshness.permitsReadsAt(1uL) shouldBe false
                                }

                                else -> error("unexpected mount generation: $mount")
                            }
                        }
                    session.projectionFreshness.value shouldBe ProjectionFreshness.Verified(2uL)
                } finally {
                    collector.cancel()
                    session.close()
                    filesDir.deleteRecursively()
                    firstRoot.deleteRecursively()
                    nextRoot.deleteRecursively()
                }
            }
        }

        test("given a verified workspace when the next activate fails then Verified is restored") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-restore-verified").toFile()
                val firstRoot = kotlin.io.path.createTempDirectory("managed-engine-restore-first").toFile()
                val nextRoot = kotlin.io.path.createTempDirectory("managed-engine-restore-next").toFile()
                var openCount = 0
                val session = engineSession(filesDir) { request ->
                    openCount += 1
                    if (openCount >= 3 && request.workspace != null) {
                        error("native open refused")
                    }
                    if (request.workspace == null) {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    } else {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.Ready(1uL, 1uL))
                    }
                }

                session.requestEngineStart()
                try {
                    session.activateWorkspace(StorageLocation(firstRoot.absolutePath), mediaChange = null)
                    val firstAuthority = checkNotNull(session.workspaceAuthority.value)
                    session.projectionFreshness.value.shouldBeInstanceOf<ProjectionFreshness.Verified>()
                    shouldThrow<IllegalStateException> {
                        session.activateWorkspace(StorageLocation(nextRoot.absolutePath), mediaChange = null)
                    }
                    session.readiness.value shouldBe EngineReadiness.Ready
                    session.workspaceAuthority.value shouldBe firstAuthority
                    session.projectionFreshness.value shouldBe
                        ProjectionFreshness.Verified(firstAuthority.projectionRevision)
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                    firstRoot.deleteRecursively()
                    nextRoot.deleteRecursively()
                }
            }
        }

        test("given the same SAF tree when activation rotates tokens then native identity is stable") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-identity").toFile()
                try {
                    val observed = mutableListOf<NativeWorkspaceSelection.Saf>()
                    var projectionRevision = 0uL
                    val session = engineSession(filesDir) { request ->
                        request.workspace
                            ?.shouldBeInstanceOf<NativeWorkspaceSelection.Saf>()
                            ?.let(observed::add)
                        defaultPort(request).apply {
                            if (request.workspace != null) {
                                projectionRevision += 1uL
                                this.projectionHighWaterRevision = projectionRevision
                            }
                        }
                    }

                    session.requestEngineStart()

                    val tree =
                        StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                    session.activateWorkspace(tree, mediaChange = null)
                    session.projectionFreshness.value shouldBe ProjectionFreshness.Verified(1uL)
                    val firstAuthority = checkNotNull(session.workspaceAuthority.value)
                    session.activateWorkspace(tree, mediaChange = null)
                    session.projectionFreshness.value shouldBe ProjectionFreshness.Verified(2uL)
                    val secondAuthority = checkNotNull(session.workspaceAuthority.value)

                    observed.size shouldBe 2
                    observed[0].stableWorkspaceId shouldBe observed[1].stableWorkspaceId
                    (observed[0].capabilityToken == observed[1].capabilityToken) shouldBe false
                    firstAuthority.workspaceId shouldBe secondAuthority.workspaceId
                    firstAuthority.generation shouldBe 1
                    secondAuthority.generation shouldBe 2
                    firstAuthority.projectionRevision shouldBe 1uL
                    secondAuthority.projectionRevision shouldBe 2uL
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given an armed StoreHandle projection failure when SAF activates then mount stays verified") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-projection-fail").toFile()
                val previousRoot = kotlin.io.path.createTempDirectory("ws-saf-projection-previous").toFile()
                try {
                    val registry = CapabilityRegistry()
                    val ports = mutableListOf<SessionFakeNativeEnginePort>()
                    var safToken: String? = null
                    val session = engineSession(filesDir, registry = registry) { request ->
                        val port =
                            when (request.workspace) {
                                null ->
                                    SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)

                                is NativeWorkspaceSelection.Direct ->
                                    SessionFakeNativeEnginePort(
                                        NativeEngineSnapshot.Ready(
                                            coreRevision = 7uL,
                                            eventSequence = 9uL,
                                        ),
                                    )

                                is NativeWorkspaceSelection.Saf -> {
                                    safToken = request.workspace.capabilityToken
                                    SessionFakeNativeEnginePort(
                                        NativeEngineSnapshot.Ready(
                                            coreRevision = 11uL,
                                            eventSequence = 13uL,
                                        ),
                                    )
                                }
                            }
                        ports += port
                        port
                    }

                    session.requestEngineStart()
                    session.activateWorkspace(StorageLocation(previousRoot.absolutePath), mediaChange = null)
                    val previousAuthority = checkNotNull(session.workspaceAuthority.value)

                    session.activateWorkspace(
                        StorageLocation("content://com.lomo.documents/tree/primary%3ALomo"),
                        mediaChange = null,
                    )
                    session.projectionFreshness.value shouldBe ProjectionFreshness.Verified(0uL)
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    val safAuthority = checkNotNull(session.workspaceAuthority.value)
                    safAuthority.generation shouldBe previousAuthority.generation + 1
                    safAuthority.workspaceId shouldBe SafWorkspaceIdentity.fromTreeUri(
                        "content://com.lomo.documents/tree/primary%3ALomo",
                    ).value
                    safAuthority.projectionRevision shouldBe 0uL
                    ports[1].portCloseCount shouldBe 1
                    ports.last().portCloseCount shouldBe 0
                    registry.resolve(checkNotNull(safToken)).shouldBeInstanceOf<SafCapabilityGrant>().treeUri shouldBe
                        "content://com.lomo.documents/tree/primary%3ALomo"
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    previousRoot.deleteRecursively()
                }
            }
        }

        test("cancelling the first selection revokes the unused grant and a restart can finish the selection") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("cancel-selection").toFile()
                try {
                    val root = StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                    val settings = FakeDirectorySettingsRepository()
                    settings.prepareRootTransition(root, mediaChange = null)
                    val interrupted = object : DirectorySettingsRepository by settings {
                        override suspend fun commitRootTransition(transitionId: String): Unit =
                            throw CancellationException("selection cancelled")
                    }
                    val registry = CapabilityRegistry()
                    val closeError = IllegalStateException("close on cancelled selection")
                    val candidate = readyPort().apply { closeFailure = closeError }
                    lateinit var token: String
                    val open = CandidateOpenContext(
                        filesDir,
                        openAdapter = { request ->
                            token = requireNotNull(request.workspace).capabilityToken
                            testRustEngineAdapter(candidate, request)
                        },
                        sessionDateFormat = { StorageFilenameFormats.DEFAULT_PATTERN },
                    )

                    val failure = shouldThrow<CancellationException> {
                        WorkspaceCandidatePreparer(open, registry).restore(
                            interrupted,
                            retryDelay = { delay(it) },
                            canRetry = { true },
                            onRecovery = { error("cancellation is not recovery") },
                            install = { _, _ -> error("cancelled workspace was published") },
                        )
                    }
                    failure.suppressed.toList() shouldBe listOf(closeError)
                    candidate.portCloseCount shouldBe 1
                    shouldThrow<CapabilityRegistryException> { registry.resolve(token) }
                    settings.currentRootLocation() shouldBe null

                    val restarted = engineSession(filesDir, settings, registry)
                    try {
                        restarted.requestEngineStart() shouldBe EngineReadiness.Ready
                        restarted.activeWorkspaceLocation.value shouldBe root
                        settings.currentRootLocation() shouldBe root
                        settings.pendingRootTransition() shouldBe null
                    } finally {
                        restarted.close()
                    }
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        for (hasPrevious in listOf(false, true)) {
            test("cold restore resumes only a first selection when previous workspace exists = $hasPrevious") {
                runTest {
                    val filesDir = kotlin.io.path.createTempDirectory("managed-engine-restore").toFile()
                    val workspace = kotlin.io.path.createTempDirectory("ws-restore").toFile()
                    val candidate = kotlin.io.path.createTempDirectory("ws-pending").toFile()
                    try {
                        val settings = FakeDirectorySettingsRepository()
                        if (hasPrevious) settings.setLocation(StorageArea.ROOT, StorageLocation(workspace.absolutePath))
                        settings.prepareRootTransition(StorageLocation(candidate.absolutePath), mediaChange = null)
                        val session = engineSession(filesDir, settings = settings) { request ->
                            val snapshot =
                                if (request.workspace == null) {
                                    NativeEngineSnapshot.AwaitingWorkspaceSelection
                                } else {
                                    NativeEngineSnapshot.Ready(coreRevision = 2uL, eventSequence = 4uL)
                                }
                            SessionFakeNativeEnginePort(snapshot)
                        }

                        session.requestEngineStart()

                        // Unconfined dispatcher runs cold-restore launch immediately.
                        session.readiness.value shouldBe
                            EngineReadiness.Ready
                        val expected = StorageLocation((if (hasPrevious) workspace else candidate).absolutePath)
                        session.activeWorkspaceLocation.value shouldBe expected
                        settings.currentRootLocation() shouldBe expected
                        settings.pendingRootTransition() shouldBe null
                        session.close()
                    } finally {
                        filesDir.deleteRecursively()
                        workspace.deleteRecursively()
                        candidate.deleteRecursively()
                    }
                }
            }
        }

        test(
            "given retained SAF projection when verification fails then notes stay readable and a retry restores writes",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-cold-refresh").toFile()
                val tree = StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                val settings = FakeDirectorySettingsRepository()
                settings.setLocation(StorageArea.ROOT, tree)
                val observed = mutableListOf<ProjectionFreshness>()
                var providerUnavailable = true
                lateinit var session: ManagedEngineSession
                val candidate =
                    SessionFakeNativeEnginePort(
                        NativeEngineSnapshot.Ready(coreRevision = 5uL, eventSequence = 8uL),
                    ).apply {
                        projectionHighWaterRevision = 41uL
                        projectionVerified = false
                        onRebuild = {
                            observed += session.mount.value.freshness
                            session.mount.value.admitsProjectionReads shouldBe true
                            session.mount.value.freshness.permitsWrites() shouldBe false
                            if (providerUnavailable) throw java.io.IOException("provider unavailable")
                        }
                    }
                session = engineSession(
                    filesDir,
                    settings = settings,
                    appScope = backgroundScope,
                    engineDispatcher = UnconfinedTestDispatcher(testScheduler),
                ) { request ->
                    if (request.workspace == null) {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    } else {
                        candidate
                    }
                }

                session.requestEngineStart()
                testScheduler.runCurrent()
                try {
                    val retained = session.mount.value
                    retained.freshness shouldBe ProjectionFreshness.Retained(41uL)
                    retained.admitsProjectionReads shouldBe true
                    retained.admitsProjectionWrites shouldBe false
                    providerUnavailable = false
                    session.activateWorkspace(tree, mediaChange = null)
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    session.activeWorkspaceLocation.value shouldBe tree
                    observed shouldBe listOf(ProjectionFreshness.Revalidating(41uL), ProjectionFreshness.Retained(41uL))
                    checkNotNull(session.workspaceAuthority.value).projectionRevision shouldBe 3uL
                    session.projectionFreshness.value shouldBe ProjectionFreshness.Verified(3uL)
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                }
            }
        }

        test(
            "given an unfinished attachment journal when restoring committed bindings then the candidate cannot leak into restoration",
        ) {
            runTest {
                val files = kotlin.io.path.createTempDirectory("explicit-media-files-").toFile()
                val workspace = kotlin.io.path.createTempDirectory("explicit-media-workspace-").toFile()
                val previous = kotlin.io.path.createTempDirectory("explicit-media-previous-").toFile()
                val candidate = kotlin.io.path.createTempDirectory("explicit-media-candidate-").toFile()
                val settings = FakeDirectorySettingsRepository()
                val root = StorageLocation(workspace.path)
                settings.setLocation(StorageArea.ROOT, root)
                settings.setLocation(StorageArea.IMAGE, StorageLocation(previous.path))
                val change = com.lomo.domain.model.MediaDirectoryChange(
                    StorageArea.IMAGE,
                    StorageLocation(previous.path),
                    StorageLocation(candidate.path),
                )
                val session = engineSession(
                    files,
                    settings = settings,
                    appScope = backgroundScope,
                    engineDispatcher = UnconfinedTestDispatcher(testScheduler),
                ) { request ->
                    SessionFakeNativeEnginePort(
                        if (request.workspace == null) {
                            NativeEngineSnapshot.AwaitingWorkspaceSelection
                        } else {
                            NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL)
                        },
                    )
                }
                try {
                    session.activateWorkspace(root, mediaChange = null)
                    session.mount.value.attachments.images shouldBe StorageLocation(previous.path)
                    settings.prepareRootTransition(root, change)
                    session.clearWorkspace()
                    session.activateWorkspace(root, change)
                    session.mount.value.attachments.images shouldBe StorageLocation(candidate.path)
                    settings.currentLocation(StorageArea.IMAGE) shouldBe StorageLocation(previous.path)

                    // Keep the durable candidate present, as when journal rollback itself fails.
                    session.activateWorkspace(root, mediaChange = null)
                    session.mount.value.attachments.images shouldBe StorageLocation(previous.path)
                    settings.pendingRootTransition()?.mediaChange shouldBe change
                } finally {
                    session.close()
                    files.deleteRecursively()
                    workspace.deleteRecursively()
                    previous.deleteRecursively()
                    candidate.deleteRecursively()
                }
            }
        }

        test(
            "given a retained candidate with failing indexing when explicitly selected then the previous verified workspace remains installed",
        ) {
            runTest {
                val files = kotlin.io.path.createTempDirectory("explicit-selection-index-").toFile()
                val previous = kotlin.io.path.createTempDirectory("previous-selection-").toFile()
                val next = kotlin.io.path.createTempDirectory("next-selection-").toFile()
                val rejected = SessionFakeNativeEnginePort(
                    NativeEngineSnapshot.Ready(coreRevision = 5uL, eventSequence = 8uL),
                ).apply {
                    projectionHighWaterRevision = 41uL
                    projectionVerified = false
                    onRebuild = { throw java.io.IOException("candidate enumeration failed") }
                }
                val session = engineSession(
                    files,
                    appScope = backgroundScope,
                    engineDispatcher = UnconfinedTestDispatcher(testScheduler),
                ) { request ->
                    val port = when {
                        request.workspace == null -> SessionFakeNativeEnginePort(
                            NativeEngineSnapshot.AwaitingWorkspaceSelection,
                        )

                        request.workspace is NativeWorkspaceSelection.Direct &&
                            request.workspace.rootPath == next -> rejected

                        else -> readyPort()
                    }
                    port
                }
                try {
                    session.activateWorkspace(StorageLocation(previous.path), mediaChange = null)
                    val authority = session.workspaceAuthority.value
                    io.kotest.assertions.throwables.shouldThrow<java.io.IOException> {
                        session.activateWorkspace(StorageLocation(next.path), mediaChange = null)
                    }.message shouldBe "candidate enumeration failed"
                    session.activeWorkspaceLocation.value shouldBe StorageLocation(previous.path)
                    session.workspaceAuthority.value shouldBe authority
                    session.projectionFreshness.value.shouldBeInstanceOf<ProjectionFreshness.Verified>()
                    rejected.portCloseCount shouldBe 1
                } finally {
                    session.close()
                    files.deleteRecursively()
                    previous.deleteRecursively()
                    next.deleteRecursively()
                }
            }
        }

        test("given durable SAF projection when cold restore completes then Ready is verified without a second scan") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-cold-refresh").toFile()
                val tree = StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                val settings = FakeDirectorySettingsRepository()
                settings.setLocation(StorageArea.ROOT, tree)
                val candidate =
                    SessionFakeNativeEnginePort(
                        NativeEngineSnapshot.Ready(coreRevision = 5uL, eventSequence = 8uL),
                    ).apply {
                        projectionHighWaterRevision = 41uL
                    }
                val session = engineSession(filesDir, settings = settings) { request ->
                    if (request.workspace == null) {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    } else {
                        candidate
                    }
                }

                session.requestEngineStart()
                try {
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    session.activeWorkspaceLocation.value shouldBe tree
                    checkNotNull(session.workspaceAuthority.value).projectionRevision shouldBe 41uL
                    session.projectionFreshness.value shouldBe ProjectionFreshness.Verified(41uL)
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                }
            }
        }

        test(
            "given candidate loses Ready during projection inspection when cold restore runs then recovery is preserved",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-commit-recheck").toFile()
                val tree = StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                val settings = FakeDirectorySettingsRepository()
                settings.setLocation(StorageArea.ROOT, tree)
                val nativeRecovery =
                    EngineFailureSnapshot(
                        category = "permission",
                        code = "saf_grant_revoked",
                        retryDisposition = "after_user_action",
                        diagnostic = "Persisted tree grant is no longer writable",
                    )
                val candidate =
                    SessionFakeNativeEnginePort(
                        NativeEngineSnapshot.Ready(coreRevision = 5uL, eventSequence = 8uL),
                    ).apply {
                        projectionHighWaterRevision = 41uL
                        onReadyReInspection = {
                            snapshot = NativeEngineSnapshot.ReadOnlyRecovery(nativeRecovery)
                        }
                    }
                val session = engineSession(filesDir, settings = settings) { request ->
                    if (request.workspace == null) {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    } else {
                        candidate
                    }
                }

                session.requestEngineStart()
                try {
                    val recovery =
                        session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    recovery.code shouldBe "saf_grant_revoked"
                    recovery.category shouldBe EngineFailureCategory.PERMISSION
                    recovery.retryLocation shouldBe tree
                    session.activeWorkspaceLocation.value shouldBe null
                    session.workspaceAuthority.value shouldBe null
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given stale cold restore when a newer root is committed then it cannot replace the newer authority") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-stale-restore").toFile()
                val staleRoot = kotlin.io.path.createTempDirectory("ws-stale-restore").toFile()
                val committedRoot = kotlin.io.path.createTempDirectory("ws-newer-commit").toFile()
                try {
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, StorageLocation(committedRoot.absolutePath))
                    settings.recoveredRootOverride = StorageLocation(staleRoot.absolutePath)
                    val session = engineSession(filesDir, settings = settings) { request ->
                        val snapshot =
                            if (request.workspace == null) {
                                NativeEngineSnapshot.AwaitingWorkspaceSelection
                            } else {
                                NativeEngineSnapshot.Ready(coreRevision = 2uL, eventSequence = 4uL)
                            }
                        SessionFakeNativeEnginePort(snapshot)
                    }

                    session.requestEngineStart()

                    session.activeWorkspaceLocation.value shouldBe null
                    session.readiness.value shouldBe EngineReadiness.AwaitingWorkspaceSelection
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    staleRoot.deleteRecursively()
                    committedRoot.deleteRecursively()
                }
            }
        }

        test("given soft Recovery open when activate runs then previous engine remains authoritative") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-soft").toFile()
                val previousRoot = kotlin.io.path.createTempDirectory("ws-prev").toFile()
                val candidateRoot = kotlin.io.path.createTempDirectory("ws-cand").toFile()
                try {
                    val closedPorts = mutableListOf<SessionFakeNativeEnginePort>()
                    val session = engineSession(filesDir) { request ->
                        val snapshot =
                            when {
                                request.workspace == null ->
                                    NativeEngineSnapshot.AwaitingWorkspaceSelection

                                request.workspace is NativeWorkspaceSelection.Direct &&
                                    request.workspace.rootPath.absolutePath ==
                                    previousRoot.absolutePath ->
                                    NativeEngineSnapshot.Ready(coreRevision = 7uL, eventSequence = 9uL)

                                else ->
                                    NativeEngineSnapshot.ReadOnlyRecovery(
                                        EngineFailureSnapshot(
                                            category = "permission",
                                            code = "saf_grant_revoked",
                                            retryDisposition = "after_user_action",
                                            diagnostic = "grant missing",
                                        ),
                                    )
                            }
                        val port = SessionFakeNativeEnginePort(snapshot)
                        closedPorts += port
                        port
                    }

                    session.requestEngineStart()
                    session.activateWorkspace(StorageLocation(previousRoot.absolutePath), mediaChange = null)
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    val readyPortCloseBefore = closedPorts.last().portCloseCount

                    val error =
                        shouldThrow<EngineCommandFailureException> {
                            session.activateWorkspace(StorageLocation(candidateRoot.absolutePath), mediaChange = null)
                        }
                    error.failure.code shouldBe "saf_grant_revoked"
                    session.readiness.value shouldBe
                        EngineReadiness.Ready
                    // Previous Ready port must remain open; only the soft-failed candidate closed.
                    closedPorts[1].portCloseCount shouldBe readyPortCloseBefore
                    closedPorts.last().portCloseCount shouldBe 1
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    previousRoot.deleteRecursively()
                    candidateRoot.deleteRecursively()
                }
            }
        }

        test("given soft candidate whose close throws when activate runs then the capability is still revoked") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-soft-close-fail").toFile()
                try {
                    val registry = CapabilityRegistry()
                    val tokens = mutableListOf<String>()
                    val session = engineSession(filesDir, registry = registry) { request ->
                        safCandidatePort(request, tokens) {
                            SessionFakeNativeEnginePort(
                                NativeEngineSnapshot.ReadOnlyRecovery(
                                    EngineFailureSnapshot(
                                        category = "permission",
                                        code = "saf_grant_revoked",
                                        retryDisposition = "after_user_action",
                                        diagnostic = "grant missing",
                                    ),
                                ),
                            ).apply {
                                closeFailure = IllegalStateException("candidate close refused")
                            }
                        }
                    }

                    session.requestEngineStart()

                    val error =
                        shouldThrow<EngineCommandFailureException> {
                            session.activateWorkspace(
                                StorageLocation("content://com.lomo.documents/tree/primary%3ALomo"),
                                mediaChange = null,
                            )
                        }

                    error.failure.code shouldBe "saf_grant_revoked"
                    error.suppressedExceptions.single().message shouldBe "candidate close refused"
                    shouldThrow<CapabilityRegistryException> { registry.resolve(tokens.single()) }
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given previous engine close failure when candidate promotes then neither engine stays published") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-retire-fail").toFile()
                try {
                    val registry = CapabilityRegistry()
                    val tokens = mutableListOf<String>()
                    val ports = mutableListOf<SessionFakeNativeEnginePort>()
                    val session = engineSession(filesDir, registry = registry) { request ->
                        safCandidatePort(request, tokens) {
                            readyPort()
                        }.also(ports::add)
                    }

                    session.requestEngineStart()
                    session.activateWorkspace(
                        StorageLocation("content://com.lomo.documents/tree/primary%3AFirst"),
                        mediaChange = null,
                    )
                    ports[1].closeFailure = IllegalStateException("previous close refused")

                    val error =
                        shouldThrow<IllegalStateException> {
                            session.activateWorkspace(
                                StorageLocation("content://com.lomo.documents/tree/primary%3ASecond"),
                                mediaChange = null,
                            )
                        }

                    error.message shouldBe "previous close refused"
                    val recovery =
                        session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    recovery.code shouldBe "workspace_retire_failed"
                    // The candidate never becomes authoritative and is released with its capability.
                    ports.last().portCloseCount shouldBe 1
                    tokens.size shouldBe 2
                    tokens.forEach { token ->
                        shouldThrow<CapabilityRegistryException> { registry.resolve(token) }
                    }
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given active engine close failure when session closes then revoke and ShuttingDown still happen") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-close-fail").toFile()
                try {
                    val registry = CapabilityRegistry()
                    val tokens = mutableListOf<String>()
                    val ports = mutableListOf<SessionFakeNativeEnginePort>()
                    val session = engineSession(filesDir, registry = registry) { request ->
                        safCandidatePort(request, tokens) {
                            readyPort()
                        }.also(ports::add)
                    }

                    session.requestEngineStart()
                    session.activateWorkspace(
                        StorageLocation("content://com.lomo.documents/tree/primary%3ALomo"),
                        mediaChange = null,
                    )
                    ports.last().closeFailure = IllegalStateException("engine close refused")

                    val error = shouldThrow<IllegalStateException> { session.close() }

                    error.message shouldBe "engine close refused"
                    session.readiness.value shouldBe EngineReadiness.ShuttingDown
                    shouldThrow<CapabilityRegistryException> { registry.resolve(tokens.single()) }
                } finally {
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given missing Direct root when cold restore runs then bind fails closed without native open") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-cold-fail").toFile()
                val parent = kotlin.io.path.createTempDirectory("managed-engine-missing-parent").toFile()
                val missing = java.io.File(parent, "nested-workspace")
                try {
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, StorageLocation(missing.absolutePath))
                    val opens = mutableListOf<NativeEngineOpenRequest>()
                    val session = engineSession(filesDir, settings = settings) { request ->
                        opens += request
                        error("native open must not run for an unbound Direct root")
                    }

                    session.requestEngineStart()

                    val recovery = session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    recovery.category shouldBe EngineFailureCategory.VALIDATION
                    recovery.code shouldBe "workspace_root_not_directory"
                    recovery.diagnostic.shouldContain("direct workspace root must be a directory")
                    opens shouldBe emptyList()
                    missing.exists() shouldBe false

                    session.resnapshot()
                    session.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>().code shouldBe
                        "workspace_root_not_directory"
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    parent.deleteRecursively()
                }
            }
        }

        test(
            "given cold restore rejected into recovery when LAN teardown and peer projection run then they report the unhosted truth",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-unhosted-lan").toFile()
                val workspace = kotlin.io.path.createTempDirectory("ws-unhosted-lan").toFile()
                try {
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, StorageLocation(workspace.absolutePath))
                    val session = engineSession(filesDir, settings = settings) { request ->
                        checkNotNull(request.workspace) { "recovery must not install bootstrap" }
                        SessionFakeNativeEnginePort(
                            NativeEngineSnapshot.ReadOnlyRecovery(
                                EngineFailureSnapshot(
                                    category = "resource_limit",
                                    code = "render_document_too_large",
                                    retryDisposition = "after_user_action",
                                    diagnostic = "RenderDocumentV1 exceeds the 8192 node limit",
                                ),
                            ),
                        )
                    }

                    session.requestEngineStart()
                        .shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                        .code shouldBe "render_document_too_large"

                    session.stopLanService() shouldBe LanServiceState(LanServicePhase.Stopped, null)
                    session.listLanPeers() shouldBe LanPeerPage(peers = emptyList(), total = 0u)
                    shouldThrow<IllegalStateException> { session.startLanService() }.message shouldBe
                        "Managed engine session has no active adapter"
                    session.close()
                } finally {
                    filesDir.deleteRecursively()
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given cold start SAF open hits transient loading once when retried automatically then workspace becomes Ready",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-transient").toFile()
                val tree = StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                val settings = FakeDirectorySettingsRepository()
                settings.setLocation(StorageArea.ROOT, tree)
                var openAttempts = 0
                val session = engineSession(
                    filesDir,
                    settings = settings,
                    appScope = backgroundScope,
                    engineDispatcher = UnconfinedTestDispatcher(testScheduler),
                    retryDelayMillis = {},
                ) { request ->
                    if (request.workspace != null) {
                        openAttempts += 1
                        if (openAttempts == 1) {
                            throw engineCommandFailure(
                                category = EngineFailureCategory.STORAGE,
                                code = "metadata_enumeration_loading",
                                retryDisposition = EngineRetryDisposition.TRANSIENT,
                                diagnostic = "Document provider is still listing: root",
                            )
                        }
                    }
                    SessionFakeNativeEnginePort(
                        if (request.workspace == null) {
                            NativeEngineSnapshot.AwaitingWorkspaceSelection
                        } else {
                            NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL)
                        },
                    )
                }
                try {
                    session.requestEngineStart() shouldBe EngineReadiness.Ready
                    openAttempts shouldBe 2
                    session.mount.value.freshness shouldBe ProjectionFreshness.Verified(0uL)
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                }
            }
        }

        test("given non-transient SAF permission error on cold start then open fails without retry") {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-saf-nontransient").toFile()
                val tree = StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                val settings = FakeDirectorySettingsRepository()
                settings.setLocation(StorageArea.ROOT, tree)
                var openAttempts = 0
                val session = engineSession(
                    filesDir,
                    settings = settings,
                    appScope = backgroundScope,
                    engineDispatcher = UnconfinedTestDispatcher(testScheduler),
                    retryDelayMillis = {},
                ) { request ->
                    if (request.workspace != null) {
                        openAttempts += 1
                        throw engineCommandFailure(
                            category = EngineFailureCategory.PERMISSION,
                            code = "saf_grant_revoked",
                            retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                            diagnostic = "Permission revoked",
                        )
                    }
                    SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                }
                try {
                    val readiness = session.requestEngineStart().shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
                    readiness.code shouldBe "saf_grant_revoked"
                    openAttempts shouldBe 1
                } finally {
                    session.close()
                    filesDir.deleteRecursively()
                }
            }
        }

        test(
            "given Revalidating or Retained mount when stage ledger queries and releases run then projection adapter admits them",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-stage-revalidating").toFile()
                val tree = StorageLocation("content://com.lomo.documents/tree/primary%3ALomo")
                val settings = FakeDirectorySettingsRepository()
                settings.setLocation(StorageArea.ROOT, tree)
                val revalidationEntered = java.util.concurrent.CountDownLatch(1)
                val allowRevalidationFinish = java.util.concurrent.CountDownLatch(1)
                var releaseCalls = 0
                var recordsCalls = 0
                val revalidatingPort =
                    SessionFakeNativeEnginePort(
                        NativeEngineSnapshot.Ready(coreRevision = 2uL, eventSequence = 3uL),
                    ).apply {
                        projectionVerified = false
                        projectionHighWaterRevision = 7uL
                        onRebuild = {
                            revalidationEntered.countDown()
                            allowRevalidationFinish.await()
                            throw java.io.IOException("provider offline")
                        }
                        onStageRecordsForOwner = {
                            recordsCalls += 1
                            emptyList()
                        }
                        onReleaseStageLease = { lease ->
                            releaseCalls += 1
                            com.lomo.nativebridge.MediaStageReleaseDto(lease.artifactId, 0uL, false)
                        }
                    }
                val ioPool = java.util.concurrent.Executors.newSingleThreadExecutor()
                val session = engineSession(
                    filesDir,
                    settings = settings,
                    appScope = backgroundScope,
                    engineDispatcher = ioPool.asCoroutineDispatcher(),
                    retryDelayMillis = {},
                ) { request ->
                    if (request.workspace == null) {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    } else {
                        revalidatingPort
                    }
                }
                try {
                    session.requestEngineStart()
                    revalidationEntered.await()
                    session.mount.value.freshness shouldBe ProjectionFreshness.Revalidating(7uL)

                    session.stageRecordsForOwner(
                        filesDir.path,
                        com.lomo.nativebridge.MediaStageOwnerKindDto.DRAFT,
                        "draft-1",
                    ) shouldBe emptyList()
                    session.releaseStageLease(
                        filesDir.path,
                        com.lomo.nativebridge.MediaStageLeaseDto(
                            "0".repeat(64),
                            com.lomo.nativebridge.MediaStageOwnerKindDto.DRAFT,
                            "draft-1",
                        ),
                    )
                    recordsCalls shouldBe 1
                    releaseCalls shouldBe 1

                    allowRevalidationFinish.countDown()
                    session.mount.first { it.freshness is ProjectionFreshness.Retained }

                    session.stageRecordsForOwner(
                        filesDir.path,
                        com.lomo.nativebridge.MediaStageOwnerKindDto.DRAFT,
                        "draft-2",
                    ) shouldBe emptyList()
                    session.releaseStageLease(
                        filesDir.path,
                        com.lomo.nativebridge.MediaStageLeaseDto(
                            "1".repeat(64),
                            com.lomo.nativebridge.MediaStageOwnerKindDto.DRAFT,
                            "draft-2",
                        ),
                    )
                    recordsCalls shouldBe 2
                    releaseCalls shouldBe 2
                } finally {
                    allowRevalidationFinish.countDown()
                    session.close()
                    ioPool.shutdownNow()
                    filesDir.deleteRecursively()
                }
            }
        }

        test(
            "given syncPrivateStateRoot when recovery holds or projection admits reads then availability matches mount",
        ) {
            runTest {
                val filesDir = kotlin.io.path.createTempDirectory("managed-engine-sync-root").toFile()
                val workspace = StorageLocation(filesDir.path)
                val settings = FakeDirectorySettingsRepository()
                settings.setLocation(StorageArea.ROOT, workspace)
                val revalidationEntered = java.util.concurrent.CountDownLatch(1)
                val allowRevalidationFinish = java.util.concurrent.CountDownLatch(1)
                val port =
                    SessionFakeNativeEnginePort(
                        NativeEngineSnapshot.Ready(coreRevision = 2uL, eventSequence = 3uL),
                    ).apply {
                        projectionVerified = false
                        projectionHighWaterRevision = 7uL
                        onRebuild = {
                            revalidationEntered.countDown()
                            allowRevalidationFinish.await()
                        }
                    }
                val ioPool = java.util.concurrent.Executors.newSingleThreadExecutor()
                val session = engineSession(
                    filesDir,
                    settings = settings,
                    appScope = backgroundScope,
                    engineDispatcher = ioPool.asCoroutineDispatcher(),
                ) { request ->
                    if (request.workspace == null) {
                        SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                    } else {
                        port
                    }
                }
                try {
                    session.requestEngineStart()
                    revalidationEntered.await()
                    session.mount.value.freshness shouldBe ProjectionFreshness.Revalidating(7uL)

                    session.syncPrivateStateRoot(filesDir.path) shouldBe "${filesDir.path}/.lomo/sync/v1"
                    port.syncPrivateStateRootCalls shouldBe 1

                    allowRevalidationFinish.countDown()
                    session.mount.first { it.freshness is ProjectionFreshness.Verified }
                    session.syncPrivateStateRoot(filesDir.path) shouldBe "${filesDir.path}/.lomo/sync/v1"
                    port.syncPrivateStateRootCalls shouldBe 2

                    session.clearWorkspace()
                    val error = shouldThrow<IllegalStateException> { session.syncPrivateStateRoot(filesDir.path) }
                    error.message shouldBe "Workspace projection does not permit this operation"
                    port.syncPrivateStateRootCalls shouldBe 2
                } finally {
                    allowRevalidationFinish.countDown()
                    session.close()
                    ioPool.shutdownNow()
                    filesDir.deleteRecursively()
                }
            }
        }

        test(
            "given retained projection revalidation when unchanged then reanchor is skipped and otherwise runs",
        ) {
            runTest {
                data class Case(val rewritten: Boolean, val resultRevision: ULong, val expectReanchor: Boolean)
                val cases = listOf(
                    Case(rewritten = false, resultRevision = 7uL, expectReanchor = false),
                    Case(rewritten = true, resultRevision = 7uL, expectReanchor = true),
                    Case(rewritten = false, resultRevision = 9uL, expectReanchor = true),
                )
                for (case in cases) {
                    val filesDir = kotlin.io.path.createTempDirectory("managed-engine-reanchor").toFile()
                    val workspace = StorageLocation(filesDir.path)
                    val settings = FakeDirectorySettingsRepository()
                    settings.setLocation(StorageArea.ROOT, workspace)
                    val invalidation = StoreInvalidationBus()
                    val revalidationEntered = java.util.concurrent.CountDownLatch(1)
                    val allowRevalidationFinish = java.util.concurrent.CountDownLatch(1)
                    val port =
                        SessionFakeNativeEnginePort(
                            NativeEngineSnapshot.Ready(coreRevision = 2uL, eventSequence = 3uL),
                        ).apply {
                            projectionVerified = false
                            projectionHighWaterRevision = 7uL
                            onRebuild = {
                                revalidationEntered.countDown()
                                allowRevalidationFinish.await()
                            }
                            rebuildResult = com.lomo.nativebridge.StoreRebuildResult(
                                memosIndexed = 2uL,
                                fileCount = 1uL,
                                attachmentCount = 0uL,
                                workspaceDigest = "a".repeat(64),
                                storeDigest = "a".repeat(64),
                                corruptLomoIsolated = 0uL,
                                highWaterRevision = case.resultRevision,
                                rewritten = case.rewritten,
                            )
                        }
                    val ioPool = java.util.concurrent.Executors.newSingleThreadExecutor()
                    val session = engineSession(
                        filesDir,
                        settings = settings,
                        appScope = backgroundScope,
                        engineDispatcher = ioPool.asCoroutineDispatcher(),
                        invalidation = invalidation,
                    ) { request ->
                        if (request.workspace == null) {
                            SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
                        } else {
                            port
                        }
                    }
                    try {
                        session.requestEngineStart()
                        revalidationEntered.await()
                        session.mount.value.freshness shouldBe ProjectionFreshness.Revalidating(7uL)
                        val postMountPublication = invalidation.publications.value
                        var invalidated = 0
                        object : androidx.paging.PagingSource<Int, String>() {
                            override fun getRefreshKey(state: androidx.paging.PagingState<Int, String>): Int? = null

                            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, String> =
                                LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                        }.also { source ->
                            source.registerInvalidatedCallback { invalidated += 1 }
                            invalidation.register(source, setOf(StoreInvalidationScope.MemoList))
                        }

                        allowRevalidationFinish.countDown()
                        session.mount.first { it.freshness is ProjectionFreshness.Verified }
                        if (case.expectReanchor) {
                            invalidated shouldBe 1
                            invalidation.publications.value.coreRevision shouldBe case.resultRevision.toLong()
                            invalidation.publications.value.eventSequence shouldBe null
                        } else {
                            invalidated shouldBe 0
                            invalidation.publications.value shouldBe postMountPublication
                        }
                    } finally {
                        allowRevalidationFinish.countDown()
                        session.close()
                        ioPool.shutdownNow()
                        filesDir.deleteRecursively()
                    }
                }
            }
        }
    }
}

private class SessionFakeNativeEnginePort(initialSnapshot: NativeEngineSnapshot) :
    WorkspaceNativeEnginePort by mockk<WorkspaceNativeEnginePort>() {
    override fun usesYearlyFolders(): Boolean = false

    var inboxCheckpoint: (() -> Unit)? = null
    var closeCheckpoint: (() -> Unit)? = null
    private var lastLanNetworkFacts: LanNetworkFacts? = null
    var preparedLanBatchId: String? = null
    var rejectedLanBatchId: String? = null
    var sentLanChunk: ByteArray? = null
    var committedLanBatchId: String? = null
    var committedLanItemIndex: UInt? = null
    val batchPreview =
        LanBatchPreview(
            batchId = "batch-managed",
            senderDeviceId = "a".repeat(64),
            senderDisplayName = "Tablet",
            itemCount = 1u,
            attachmentCount = 0u,
            totalBytes = 4uL,
            titles = listOf("Preview"),
        )
    val sessionChallenge =
        LanSessionChallenge(
            sessionId = "b".repeat(32),
            peerDeviceId = "a".repeat(64),
            transcriptToSign = byteArrayOf(1, 2, 3),
            deadlineMs = 61_000,
        )
    val runtimeInbox =
        LanRuntimeInbox(
            pairingChallenges = emptyList(),
            sessionChallenges = listOf(sessionChallenge),
            activeSessions = emptyList(),
            pendingBatches =
            listOf(
                LanPendingBatch(
                    sessionId = sessionChallenge.sessionId,
                    preview = batchPreview,
                ),
            ),
            batchRecoveries =
            listOf(
                LanBatchRecovery(
                    sessionId = sessionChallenge.sessionId,
                    preview = batchPreview,
                    decision = LanReceivedBatchDecision.Approved,
                    drive = LanReceivedBatchDrive.ReadyToCommit,
                    confirmedBytes = 0uL,
                    items =
                    listOf(
                        LanReceivedItemRecovery.Committed(
                            itemId = "item-managed",
                            itemIndex = 0u,
                            memoId = "memo-managed",
                        ),
                    ),
                ),
            ),
            committableItems = emptyList(),
            outgoingBatches = emptyList(),
        )

    override fun updateLanNetworkSnapshot(snapshot: LanNetworkFacts) {
        lastLanNetworkFacts = snapshot
    }

    override fun startLanService(): LanServiceState {
        val host = checkNotNull(lastLanNetworkFacts).candidates.single().host
        return LanServiceState(LanServicePhase.Listening, "$host:43123")
    }

    override fun stopLanService(): LanServiceState = LanServiceState(LanServicePhase.Stopped, null)

    override fun awaitLanInbox(lastGeneration: ULong, timeoutMs: ULong): LanInboxWait {
        inboxCheckpoint?.invoke()
        return LanInboxWait(
            generation = lastGeneration,
            inbox = runtimeInbox,
            rejectedConnectionCount = 0uL,
            lastRejectionDiagnostic = null,
        )
    }

    override fun beginLanSession(peerDeviceId: String, nowMs: Long, ttlMs: Long): LanSessionChallenge = sessionChallenge

    override fun prepareLanBatch(sessionId: String, batchId: String, items: List<LanSendItemPlan>) {
        preparedLanBatchId = batchId
    }

    override fun rejectLanBatch(sessionId: String, batchId: String, rejectedAtMs: Long) {
        rejectedLanBatchId = batchId
    }

    override fun sendLanBatchChunks(chunks: List<LanChunkSend>) {
        sentLanChunk = chunks.lastOrNull()?.plaintext
    }

    override fun lanUnconfirmedBatchChunks(batchId: String, itemIndex: UInt, attachmentSlot: UInt): List<UInt> =
        listOf(0u)

    override fun commitReceivedLanItem(
        batchId: String,
        itemIndex: UInt,
        nowMs: Long,
    ): com.lomo.nativebridge.StoreMemoCommit {
        committedLanBatchId = batchId
        committedLanItemIndex = itemIndex
        return nativeLanCommit()
    }

    override fun listLanPeers(): LanPeerPage = LanPeerPage(emptyList(), 0u)

    var onStageRecordsForOwner: (() -> List<com.lomo.nativebridge.MediaStageRecordDto>)? = null
    var onReleaseStageLease: (
        (
            com.lomo.nativebridge.MediaStageLeaseDto,
        ) -> com.lomo.nativebridge.MediaStageReleaseDto
    )? = null

    override fun stageRecordsForOwner(
        mediaRoot: String,
        ownerKind: com.lomo.nativebridge.MediaStageOwnerKindDto,
        ownerId: String,
    ): List<com.lomo.nativebridge.MediaStageRecordDto> = onStageRecordsForOwner?.invoke() ?: emptyList()

    override fun releaseStageLease(
        mediaRoot: String,
        lease: com.lomo.nativebridge.MediaStageLeaseDto,
    ): com.lomo.nativebridge.MediaStageReleaseDto = onReleaseStageLease?.invoke(lease)
        ?: com.lomo.nativebridge.MediaStageReleaseDto(lease.artifactId, 0uL, false)

    var snapshot: NativeEngineSnapshot = initialSnapshot
    var portCloseCount: Int = 0
    var closeFailure: Throwable? = null
    var rebuildCount: Int = 0
    var onRebuild: (() -> Unit)? = null
    var rebuildResult: com.lomo.nativebridge.StoreRebuildResult? = null
    var projectionHighWaterRevision: ULong = 0uL
    var projectionVerified: Boolean = true

    /**
     * Fires once on the first `state()` re-read after Ready was already observed: emulates the
     * boundary losing Ready between the open receipt and the projection inspection re-read.
     */
    var onReadyReInspection: (() -> Unit)? = null
    private var readyStateReads: Int = 0

    val stateReadThreads = mutableListOf<String>()

    override fun state(): NativeEngineSnapshot {
        stateReadThreads += Thread.currentThread().name
        val current = snapshot
        if (current is NativeEngineSnapshot.Ready) {
            readyStateReads += 1
            if (readyStateReads > 1 && onReadyReInspection != null) {
                val hook = onReadyReInspection
                onReadyReInspection = null
                hook?.invoke()
                return snapshot
            }
        }
        return current
    }

    /**
     * Emulates the production open contract: the receipt carries the projection revision the
     * initial rebuild committed — the same fact `queryMemos` would report at this instant.
     */
    override fun openWorkspaceSession(
        host: com.lomo.nativebridge.PlatformBatchHost,
        timeZone: String,
        dateFormat: String,
        mediaStageRoot: String,
    ): com.lomo.nativebridge.SessionOpenResult = com.lomo.nativebridge.SessionOpenResult(
        projectionVerified = projectionVerified,
        deviceId = "session-fake-device",
        projectionRevision = projectionHighWaterRevision,
    )

    override fun renderMarkdown(content: String, schemaVersion: UInt): MarkdownRenderDocument = MarkdownRenderDocument(
        sourceByteLength = content.encodeToByteArray().size.toULong(),
        plainText = "rendered:$content",
        tagNames = emptyList(),
        attachments = emptyList(),
        blocks = emptyList(),
    )

    override fun startRebuild(batchSize: UInt): com.lomo.nativebridge.StoreRebuildResult {
        rebuildCount += 1
        onRebuild?.invoke() ?: error("store rebuild not expected")
        return rebuildResult ?: com.lomo.nativebridge.StoreRebuildResult(
            memosIndexed = 2uL,
            fileCount = 1uL,
            attachmentCount = 0uL,
            workspaceDigest = "a".repeat(64),
            storeDigest = "a".repeat(64),
            corruptLomoIsolated = 0uL,
            highWaterRevision = 3uL,
            rewritten = true,
        )
    }

    var syncPrivateStateRootCalls: Int = 0

    override fun syncPrivateStateRoot(workspaceRoot: String): String {
        syncPrivateStateRootCalls += 1
        return "$workspaceRoot/.lomo/sync/v1"
    }

    override fun close() {
        closeCheckpoint?.invoke()
        portCloseCount += 1
        closeFailure?.let { throw it }
    }
}

/**
 * Bootstrap requests get an Awaiting port; SAF candidate requests record their rotated token and
 * build the scenario's candidate port.
 */
private fun safCandidatePort(
    request: NativeEngineOpenRequest,
    tokens: MutableList<String>,
    candidate: () -> SessionFakeNativeEnginePort,
): SessionFakeNativeEnginePort {
    val saf =
        request.workspace as? NativeWorkspaceSelection.Saf
            ?: return SessionFakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
    tokens += saf.capabilityToken
    return candidate()
}

private fun nativeLanCommit(memoId: String = "memo-received"): com.lomo.nativebridge.StoreMemoCommit =
    com.lomo.nativebridge.StoreMemoCommit(
        operationId = "lan-$memoId",
        memoId = memoId,
        coreRevision = 1uL,
        eventSequence = 1uL,
        contentRevision = 1uL,
        fileFingerprint = "fp",
        scopes = listOf(com.lomo.nativebridge.StoreInvalidationScope.MEMO_LIST),
        idempotentReplay = false,
    )

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.engineSession(
    filesDir: File,
    settings: DirectorySettingsRepository = FakeDirectorySettingsRepository(),
    registry: CapabilityRegistry = CapabilityRegistry(),
    appScope: CoroutineScope = backgroundScope + UnconfinedTestDispatcher(testScheduler),
    engineDispatcher: CoroutineDispatcher = Dispatchers.IO,
    invalidation: StoreInvalidationBus = StoreInvalidationBus(),
    ownsNativeEngine: WorkspaceProcessDuty = WorkspaceProcessDuty.OWNED,
    dateFormat: String = StorageFilenameFormats.DEFAULT_PATTERN,
    retryDelayMillis: suspend (Long) -> Unit = { delay(it) },
    open: (NativeEngineOpenRequest) -> SessionFakeNativeEnginePort = ::defaultPort,
): ManagedEngineSession = ManagedEngineSession(
    candidateOpen = CandidateOpenContext(
        filesDir = filesDir,
        openAdapter = { request -> testRustEngineAdapter(open(request), request, invalidation) },
        sessionDateFormat = { dateFormat },
    ),
    capabilityRegistry = registry,
    directorySettingsRepository = settings,
    appScope = appScope,
    invalidation = invalidation,
    engineDispatcher = engineDispatcher,
    ownsNativeEngine = ownsNativeEngine,
    retryDelayMillis = retryDelayMillis,
)

private fun defaultPort(request: NativeEngineOpenRequest): SessionFakeNativeEnginePort =
    if (request.workspace == null) {
        SessionFakeNativeEnginePort(
            NativeEngineSnapshot.AwaitingWorkspaceSelection,
        )
    } else {
        readyPort()
    }

private fun readyPort() = SessionFakeNativeEnginePort(
    NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL),
)
