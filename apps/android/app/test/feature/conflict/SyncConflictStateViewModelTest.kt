package com.lomo.app.feature.conflict

import com.lomo.app.feature.common.APP_FLOW_STOP_TIMEOUT_MILLIS
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.collectWhileSubscribed
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeMemoMutationRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.RemoteSyncBackendLabel
import com.lomo.domain.model.RemoteSyncBinaryConflictFacts
import com.lomo.domain.model.RemoteSyncCenterFailure
import com.lomo.domain.model.RemoteSyncConflictPage
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.RemoteSyncConflictResolveResult
import com.lomo.domain.model.RemoteSyncConflictSessionState
import com.lomo.domain.model.RemoteSyncMarkdownConflictFacts
import com.lomo.domain.model.RemoteSyncOverview
import com.lomo.domain.model.RemoteSyncSessionPhase
import com.lomo.domain.model.RemoteSyncSessionProgress
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.RemoteSyncCenterRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.ObserveDirectWorkspaceRootUseCase
import com.lomo.domain.usecase.RemoteSyncConflictDialogUseCase
import com.lomo.domain.usecase.SyncProviderRegistry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class SyncConflictStateViewModelTest : AppFunSpec() {
    private val mainDispatcher = StandardTestDispatcher()

    init {
        extension(MainDispatcherExtension(mainDispatcher))

        test("workspaceRoot remains null until Direct workspace mount is Ready and Verified") {
            runTest(mainDispatcher) {
                val readiness = FakeEngineReadinessRepository(initial = EngineReadiness.Opening)
                val ioDispatcher =
                    Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-io-thread") }
                        .asCoroutineDispatcher()
                try {
                    val viewModel =
                        createViewModel(
                            readiness = readiness,
                            remoteRepo = RecordingThreadRemoteSyncRepository(),
                            ioDispatcher = ioDispatcher,
                        )
                    collectWhileSubscribed(viewModel.workspaceRoot)
                    advanceUntilIdle()
                    viewModel.workspaceRoot.value.shouldBeNull()

                    readiness.activateWorkspace(StorageLocation("/tmp/conflict-ws"), mediaChange = null)
                    readiness.publishProjectionFreshness(ProjectionFreshness.Retained(1uL))
                    advanceUntilIdle()
                    viewModel.workspaceRoot.value.shouldBeNull()

                    readiness.publish(
                        EngineReadiness.ReadOnlyRecovery(
                            category = EngineFailureCategory.CONFLICT,
                            code = "memo_identity_unresolved",
                            retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                            diagnostic = "conflict",
                        ),
                    )
                    advanceUntilIdle()
                    viewModel.workspaceRoot.value.shouldBeNull()

                    readiness.activateWorkspace(StorageLocation("/tmp/conflict-ws"), mediaChange = null)
                    advanceUntilIdle()
                    viewModel.workspaceRoot.value shouldBe File("/tmp/conflict-ws").absolutePath
                } finally {
                    ioDispatcher.close()
                }
            }
        }

        test("loadRemoteOpenSession executes repository work on dispatcherProvider io") {
            runTest(mainDispatcher) {
                val readiness = FakeEngineReadinessRepository(initial = EngineReadiness.Opening)
                readiness.activateWorkspace(StorageLocation("/tmp/conflict-ws"), mediaChange = null)
                val directRoot = File("/tmp/conflict-ws").absolutePath
                val remoteRepo = RecordingThreadRemoteSyncRepository()
                val ioDispatcher =
                    Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "sync-conflict-io") }
                        .asCoroutineDispatcher()
                try {
                    val viewModel =
                        createViewModel(
                            readiness = readiness,
                            remoteRepo = remoteRepo,
                            ioDispatcher = ioDispatcher,
                        )

                    viewModel.loadRemoteOpenSession(directRoot).shouldBeNull()

                    remoteRepo.configCalls shouldBe 1
                    remoteRepo.configThreadName shouldStartWith "sync-conflict-io"
                } finally {
                    ioDispatcher.close()
                }
            }
        }

        test("workspaceRoot resets stale Direct path after WhileSubscribed timeout expires") {
            runTest(mainDispatcher) {
                val readiness = FakeEngineReadinessRepository(initial = EngineReadiness.Opening)
                readiness.activateWorkspace(StorageLocation("/tmp/conflict-ws"), mediaChange = null)
                val ioDispatcher =
                    Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "stale-replay-io") }
                        .asCoroutineDispatcher()
                try {
                    val viewModel =
                        createViewModel(
                            readiness = readiness,
                            remoteRepo = RecordingThreadRemoteSyncRepository(),
                            ioDispatcher = ioDispatcher,
                        )
                    val firstCollector = launch { viewModel.workspaceRoot.collect {} }
                    runCurrent()
                    viewModel.workspaceRoot.value shouldBe File("/tmp/conflict-ws").absolutePath

                    firstCollector.cancel()
                    advanceTimeBy(APP_FLOW_STOP_TIMEOUT_MILLIS + 1L)
                    runCurrent()

                    val safUri = "content://com.android.externalstorage.documents/tree/primary%3ALomo"
                    readiness.activateWorkspace(StorageLocation(safUri), mediaChange = null)
                    viewModel.workspaceRoot.value.shouldBeNull()

                    val reEmissions = mutableListOf<String?>()
                    val secondCollector = backgroundScope.launch { viewModel.workspaceRoot.collect(reEmissions::add) }
                    runCurrent()
                    reEmissions shouldBe listOf(null)
                    viewModel.workspaceRoot.value.shouldBeNull()
                    secondCollector.cancel()
                } finally {
                    ioDispatcher.close()
                }
            }
        }

        test("loadRemoteOpenSession fences stale roots and concurrent switches without swallowing unchanged failures") {
            runTest(mainDispatcher) {
                val readiness = FakeEngineReadinessRepository(initial = EngineReadiness.Opening)
                val directRoot = File("/tmp/conflict-ws").absolutePath
                var failureMode = FailureMode.NONE
                val remoteRepo =
                    RecordingThreadRemoteSyncRepository(
                        onConfigSummary = {
                            when (failureMode) {
                                FailureMode.NONE -> Unit

                                FailureMode.CONCURRENT_SAF_SWITCH,
                                FailureMode.CANCELLED_DURING_SWITCH,
                                -> {
                                    val saf = "content://com.android.externalstorage.documents/tree/primary%3ALomo"
                                    readiness.activateWorkspace(StorageLocation(saf), mediaChange = null)
                                    if (failureMode == FailureMode.CANCELLED_DURING_SWITCH) {
                                        throw CancellationException("conflict poll cancelled during switch")
                                    }
                                    throw RemoteSyncCenterFailure(
                                        category = "validation",
                                        code = "sync_local_pull_requires_direct_workspace",
                                        retryDisposition = "never",
                                        diagnostic = "switched",
                                    )
                                }

                                FailureMode.UNCHANGED_MOUNT_FAILURE ->
                                    throw RemoteSyncCenterFailure(
                                        category = "validation",
                                        code = "sync_local_pull_requires_direct_workspace",
                                        retryDisposition = "never",
                                        diagnostic = "unexpected failure",
                                    )
                            }
                        },
                    )
                val ioDispatcher =
                    Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "switch-fence-io") }
                        .asCoroutineDispatcher()
                try {
                    val viewModel =
                        createViewModel(
                            readiness = readiness,
                            remoteRepo = remoteRepo,
                            ioDispatcher = ioDispatcher,
                        )

                    viewModel.loadRemoteOpenSession(directRoot).shouldBeNull()
                    remoteRepo.configCalls shouldBe 0

                    readiness.activateWorkspace(StorageLocation("/tmp/conflict-ws"), mediaChange = null)
                    failureMode = FailureMode.CONCURRENT_SAF_SWITCH
                    viewModel.loadRemoteOpenSession(directRoot).shouldBeNull()
                    remoteRepo.configCalls shouldBe 1

                    readiness.activateWorkspace(StorageLocation("/tmp/conflict-ws"), mediaChange = null)
                    failureMode = FailureMode.UNCHANGED_MOUNT_FAILURE
                    shouldThrow<RemoteSyncCenterFailure> {
                        viewModel.loadRemoteOpenSession(directRoot)
                    }.code shouldBe "sync_local_pull_requires_direct_workspace"

                    readiness.activateWorkspace(StorageLocation("/tmp/conflict-ws"), mediaChange = null)
                    failureMode = FailureMode.CANCELLED_DURING_SWITCH
                    shouldThrow<CancellationException> {
                        viewModel.loadRemoteOpenSession(directRoot)
                    }.message shouldBe "conflict poll cancelled during switch"
                } finally {
                    ioDispatcher.close()
                }
            }
        }
    }

    private enum class FailureMode {
        NONE,
        CONCURRENT_SAF_SWITCH,
        UNCHANGED_MOUNT_FAILURE,
        CANCELLED_DURING_SWITCH,
    }

    private fun createViewModel(
        readiness: FakeEngineReadinessRepository,
        remoteRepo: RemoteSyncCenterRepository,
        ioDispatcher: CoroutineDispatcher,
    ): SyncConflictStateViewModel = SyncConflictStateViewModel(
        syncProviderRegistry = SyncProviderRegistry(emptySet()),
        remoteSyncConflictDialogUseCase =
        RemoteSyncConflictDialogUseCase(
            remoteSyncCenterRepository = remoteRepo,
            memoRepository = FakeMemoMutationRepository(FakeMemoStore()),
            backups = { error("Loading the conflict indicator cannot publish backups") },
        ),
        observeDirectWorkspaceRootUseCase = ObserveDirectWorkspaceRootUseCase(readiness),
        dispatcherProvider = DispatcherProvider(mainDispatcher, io = ioDispatcher),
    )

    private class RecordingThreadRemoteSyncRepository(private val onConfigSummary: suspend () -> Unit = {}) :
        RemoteSyncCenterRepository {
        var configThreadName: String = ""
        var configCalls: Int = 0

        override suspend fun overview(workspaceRoot: String): RemoteSyncOverview {
            configCalls += 1
            configThreadName = Thread.currentThread().name
            onConfigSummary()
            return RemoteSyncOverview(
                session = RemoteSyncSessionProgress(RemoteSyncSessionPhase.Idle, 0, null, false),
                backend = RemoteSyncBackendLabel.Git,
                attentionCount = 0,
                lastVerifiedAtEpochMillis = null,
                schedulePolicyLabel = null,
            )
        }

        override suspend fun requestCancel(workspaceRoot: String): RemoteSyncSessionProgress =
            overview(workspaceRoot).session

        override fun listConflicts(workspaceRoot: String, cursor: Int, limit: Int): RemoteSyncConflictPage =
            RemoteSyncConflictPage(
                session = RemoteSyncConflictSessionState.Absent,
                sessionId = "",
                conflictRevision = 0L,
                items = emptyList(),
                nextCursor = null,
            )

        override fun resolveConflicts(
            workspaceRoot: String,
            expectedRevision: Long,
            resolutions: List<RemoteSyncConflictResolution>,
        ): RemoteSyncConflictResolveResult = error("unused")

        override fun markdownConflictFacts(
            workspaceRoot: String,
            path: RemoteSyncConflictPath,
            mergedDraft: String?,
        ): RemoteSyncMarkdownConflictFacts = error("unused")

        override fun binaryConflictFacts(
            workspaceRoot: String,
            path: RemoteSyncConflictPath,
        ): RemoteSyncBinaryConflictFacts = error("unused")
    }
}
