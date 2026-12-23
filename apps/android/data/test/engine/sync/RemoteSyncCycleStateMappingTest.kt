package com.lomo.data.engine.sync

import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.withDataModules
import com.lomo.domain.model.RemoteSyncSessionPhase
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncPhase
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.repository.UnifiedSyncProvider
import com.lomo.domain.usecase.SyncProviderRegistry
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.koin.core.qualifier.named
import org.koin.dsl.module

class RemoteSyncCycleStateMappingTest : DataFunSpec() {
    init {
        test("configured remote providers surface durable phases, failures and completion to their subscribers") {
            runTest {
                var status = noRecord()
                val store = RustSyncCycleStatusStore(
                    SyncStatusReader { status },
                    WorkspaceFilesystemRoot { "/notes" },
                    backgroundScope,
                    StandardTestDispatcher(testScheduler),
                )
                withDataModules(module { single { store } }) {
                    val registry = SyncProviderRegistry(get<Set<UnifiedSyncProvider>>(named<UnifiedSyncProvider>()))
                    for (backend in listOf(SyncBackendType.GIT, SyncBackendType.WEBDAV, SyncBackendType.S3)) {
                        val provider = checkNotNull(registry.active(backend))
                        suspend fun reported(value: RemoteSyncCycleStatus): UnifiedSyncState {
                            status = value.copy(backendKind = backend.storageValue())
                            testScheduler.runCurrent()
                            return provider.syncState().first()
                        }
                        reported(noRecord()) shouldBe UnifiedSyncState.Idle
                        val planning = record(phase = RemoteSyncCycleStatus.PHASE_RUNNING)
                        reported(planning) shouldBe UnifiedSyncState.Running(backend, UnifiedSyncPhase.LISTING)
                        val applying = planning.copy(stage = RemoteSyncCycleStatus.STAGE_APPLYING)
                        val phase = if (backend == SyncBackendType.GIT) {
                            UnifiedSyncPhase.COMMITTING
                        } else {
                            UnifiedSyncPhase.UPLOADING
                        }
                        reported(applying) shouldBe UnifiedSyncState.Running(backend, phase)
                        val failure = reported(
                            record(
                                phase = RemoteSyncCycleStatus.PHASE_FAILED,
                                failureCode = "network",
                                failureMessage = "timeout",
                                finishedAtMs = 42L,
                            ),
                        ).shouldBeInstanceOf<UnifiedSyncState.Error>()
                        failure.error.provider shouldBe backend
                        failure.error.message shouldBe "timeout"
                        failure.error.providerCode shouldBe if (backend == SyncBackendType.GIT) "network" else "UNKNOWN"
                        failure.timestamp shouldBe 42L
                        val completed = record(
                            phase = RemoteSyncCycleStatus.PHASE_COMPLETED,
                            ensurePresentCount = 4,
                            ensureAbsentCount = 1,
                            pullPresentCount = 2,
                            pagesApplied = 2,
                            finishedAtMs = 99L,
                        )
                        reported(completed) shouldBe
                            UnifiedSyncState.Success(backend, 99L, "ensure=5 pull=2 conflicts=0 pages=2")
                    }
                }
            }
        }

        test("missing record maps to Idle across providers and session") {
            val status: RemoteSyncCycleStatus? = null

            status.toUnifiedSyncState(SyncBackendType.GIT) shouldBe UnifiedSyncState.Idle

            noRecord().toUnifiedSyncState(SyncBackendType.GIT) shouldBe UnifiedSyncState.Idle
            val session = status.toSessionProgress()
            session.phase shouldBe RemoteSyncSessionPhase.Idle
            session.canCancel shouldBe false
        }

        test("running non-apply stage maps to Running(LISTING) and session Plan") {
            val status = record(phase = RemoteSyncCycleStatus.PHASE_RUNNING)

            status.toUnifiedSyncState(SyncBackendType.GIT) shouldBe
                UnifiedSyncState.Running(SyncBackendType.GIT, UnifiedSyncPhase.LISTING)

            val session = status.toSessionProgress()
            session.phase shouldBe RemoteSyncSessionPhase.Plan
            session.canCancel shouldBe true
        }

        test("running applying stage maps to Running(COMMITTING) and session Apply") {
            val status =
                record(
                    phase = RemoteSyncCycleStatus.PHASE_RUNNING,
                    stage = RemoteSyncCycleStatus.STAGE_APPLYING,
                    pagesApplied = 3,
                )

            status.toUnifiedSyncState(SyncBackendType.GIT) shouldBe
                UnifiedSyncState.Running(SyncBackendType.GIT, UnifiedSyncPhase.COMMITTING)

            val session = status.toSessionProgress()
            session.phase shouldBe RemoteSyncSessionPhase.Apply
            session.completedActions shouldBe 3
            session.canCancel shouldBe true
        }

        test("running record with persisted cancel request maps to Cancelling without cancel affordance") {
            val status =
                record(
                    phase = RemoteSyncCycleStatus.PHASE_RUNNING,
                    cancelRequested = true,
                )

            val session = status.toSessionProgress()
            session.phase shouldBe RemoteSyncSessionPhase.Cancelling
            session.canCancel shouldBe false
        }

        test("completed record maps to Success with durable timestamp and real counts") {
            val status =
                record(
                    phase = RemoteSyncCycleStatus.PHASE_COMPLETED,
                    ensurePresentCount = 4,
                    ensureAbsentCount = 1,
                    pullPresentCount = 2,
                    openConflictCount = 0,
                    pagesApplied = 2,
                    finishedAtMs = 1_700_000_000_000L,
                )

            val unified = status.toUnifiedSyncState(SyncBackendType.GIT)
            unified.shouldBeInstanceOf<UnifiedSyncState.Success>()
            unified.timestamp shouldBe 1_700_000_000_000L
            unified.summary shouldBe "ensure=5 pull=2 conflicts=0 pages=2"

            status.toSessionProgress().phase shouldBe RemoteSyncSessionPhase.Completed
        }

        test("completed record with open conflicts projects session ConflictOpen") {
            val status =
                record(
                    phase = RemoteSyncCycleStatus.PHASE_COMPLETED,
                    openConflictCount = 2,
                )

            status.toSessionProgress().phase shouldBe RemoteSyncSessionPhase.ConflictOpen
        }

        test("failed record maps to Error preserving durable code message and timestamp") {
            val status =
                record(
                    phase = RemoteSyncCycleStatus.PHASE_FAILED,
                    failureCode = "remote_unreachable",
                    failureMessage = "endpoint refused connection",
                    finishedAtMs = 42L,
                )

            val unified = status.toUnifiedSyncState(SyncBackendType.GIT)
            unified.shouldBeInstanceOf<UnifiedSyncState.Error>()
            unified.error.providerCode shouldBe "remote_unreachable"
            unified.error.message shouldBe "endpoint refused connection"
            unified.timestamp shouldBe 42L

            status.toSessionProgress().phase shouldBe RemoteSyncSessionPhase.Failed
        }

        test("cancelled record maps to cancellation-coded Error and session Cancelled") {
            val status =
                record(
                    phase = RemoteSyncCycleStatus.PHASE_CANCELLED,
                    finishedAtMs = 77L,
                )

            val unified = status.toUnifiedSyncState(SyncBackendType.GIT)
            unified.shouldBeInstanceOf<UnifiedSyncState.Error>()
            unified.error.providerCode shouldBe "sync_cycle_cancelled"
            unified.error.message shouldBe "sync cycle cycle-000007 cancelled"
            unified.timestamp shouldBe 77L

            val session = status.toSessionProgress()
            session.phase shouldBe RemoteSyncSessionPhase.Cancelled
            session.canCancel shouldBe false
        }
    }
}

private fun noRecord(): RemoteSyncCycleStatus = record(phase = RemoteSyncCycleStatus.PHASE_IDLE).copy(hasRecord = false)

private fun record(
    phase: String,
    stage: String = RemoteSyncCycleStatus.STAGE_PLANNING,
    ensurePresentCount: Int = 0,
    ensureAbsentCount: Int = 0,
    pullPresentCount: Int = 0,
    openConflictCount: Int = 0,
    pagesApplied: Int = 0,
    failureCode: String? = null,
    failureMessage: String? = null,
    cancelRequested: Boolean = false,
    finishedAtMs: Long? = null,
): RemoteSyncCycleStatus = RemoteSyncCycleStatus(
    hasRecord = true,
    cycleSeq = 7L,
    cycleId = "cycle-000007",
    fenceKey = "fence",
    backendKind = "git",
    sessionId = "session",
    applyRemote = true,
    phase = phase,
    stage = stage,
    ensurePresentCount = ensurePresentCount,
    ensureAbsentCount = ensureAbsentCount,
    pullPresentCount = pullPresentCount,
    openConflictCount = openConflictCount,
    holdCount = 0,
    localEntryCount = 0,
    remoteListedCount = 0,
    baselineEntryCount = 0,
    pagesApplied = pagesApplied,
    baselineAdvanced = phase == RemoteSyncCycleStatus.PHASE_COMPLETED,
    retryDisposition = "never",
    failureCode = failureCode,
    failureMessage = failureMessage,
    cancelRequested = cancelRequested,
    startedAtMs = 10L,
    updatedAtMs = 20L,
    finishedAtMs = finishedAtMs,
    lastSuccessfulAtMs = null,
    stateStamp = 9L,
)
