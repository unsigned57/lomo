package com.lomo.data.repository

import com.lomo.data.diagnostics.RingBufferEngineDiagnosticsRecorder
import com.lomo.data.engine.SessionNativeBridge
import com.lomo.data.engine.store.BoltFfiStorePort
import com.lomo.data.engine.store.StoreMemoQuery
import com.lomo.data.engine.store.StoreNativeBridge
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeEngineReadinessRepository
import com.lomo.data.testing.fakes.FakeReminderCoordinator
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.EngineDiagnosticEvent
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoCreateAttempt
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.nativebridge.EmptyTrashCancellation
import com.lomo.nativebridge.EngineError
import com.lomo.nativebridge.EngineFailure
import com.lomo.nativebridge.SessionEmptyTrashResult
import com.lomo.nativebridge.StoreInvalidationScope
import com.lomo.nativebridge.StoreMemoBatchCommit
import com.lomo.nativebridge.StoreMemoDeletedMemo
import com.lomo.nativebridge.StoreRebuildResult
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Inject only native failures and schedules that a normal local directory cannot reproduce. */
class StoreFailuresTest : DataFunSpec() {
    private val bridge = mockk<StoreNativeBridge>()
    private val native = mockk<SessionNativeBridge>()
    private val bus = StoreInvalidationBus()
    private val port = BoltFfiStorePort(bridge, native, bus)
    private val diagnostics = RingBufferEngineDiagnosticsRecorder()
    private val alarms = FakeReminderCoordinator()
    private val media = RecordingMediaRepository()
    private val readiness = FakeEngineReadinessRepository()
    private val reader = StoreMemoQueryRepository(port, bus, readiness)
    private val writer = StoreMemoMutationRepository(
        port = port,
        reminderScheduler = alarms,
        writeLease = ProcessWorkspaceMutationLease(readiness),
        invalidation = bus,
        diagnostics = diagnostics,
        mediaCommit = mockk(),
        storagePreferencesRepository = mockk(),
    )
    private val trash = StoreMemoTrashRepository(
        port,
        alwaysWritableWorkspaceMutationLease(),
        bus,
        readiness,
        alarms,
        media,
    )
    private val failure = EngineFailure("storage", "disk_full", "after_user_action", "op", "scan", "disk full")
    private val note = Memo(
        id = "note",
        timestamp = 1L,
        rawContent = "note",
        content = "note",
        dateKey = "2026_08_15",
        contentRevision = 1L,
        fileFingerprint = "before",
    )
    private val unchanged = StoreRebuildResult(1uL, 1uL, 0uL, "root", "index", 0uL, 1uL, false)
    private val first = batch(1uL, "first", "a", "b")
    private val rest = batch(2uL, "last", "c")

    init {
        test("a read-only projection can refresh but cannot accept writes or restore a note") {
            readiness.publishProjectionFreshness(ProjectionFreshness.Unavailable)
            val request = MemoCreateAttempt(MemoOperationId.mint(), DraftId.mint(), "test", 1234L)
            shouldThrow<IllegalStateException> { writer.saveMemo(request) {} }
            diagnostics.events.value.single().shouldBeInstanceOf<EngineDiagnosticEvent.Rejected>()
                .failure.code shouldBe "write_admission_refused"
            shouldThrow<EngineCommandFailureException> {
                trash.restoreMemo(note, MemoOperationId.mint())
            }.failure.code shouldBe "projection_not_ready"
            mockEvery { bridge.startRebuild(any()) } returns unchanged
            val page = trash.getDeletedMemosPagingSource()
            writer.refreshMemos()
            page.invalid shouldBe false
            reader.isSyncing().first() shouldBe false
            alarms.syncForMemoCalls shouldBe emptyList()
        }

        test("the refresh indicator stays visible until the last overlapping scan finishes") {
            coroutineScope {
                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                mockEvery { bridge.startRebuild(any()) } answers {
                    if (started.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
                    unchanged
                }
                val slow = launch { writer.refreshMemos() }
                try {
                    started.await()
                    reader.isSyncing().first() shouldBe true
                    writer.refreshMemos()
                    reader.isSyncing().first() shouldBe true
                } finally {
                    release.countDown()
                }
                slow.join()
                reader.isSyncing().first() shouldBe false
            }
        }

        test("failed reads and scans surface the original storage failure and end the refresh") {
            val error = EngineError.Failure(failure)
            mockEvery { bridge.getMemo(any()) } throws error
            mockEvery { bridge.queryMemos(any(), any(), any(), any(), any()) } throws error
            mockEvery { bridge.startRebuild(any()) } throws error
            shouldThrow<EngineCommandFailureException> { reader.getMemoById(note.id) }.failure.jobId shouldBe "scan"
            shouldThrow<EngineCommandFailureException> {
                port.queryMemos(StoreMemoQuery(), null, 10)
            }.failure.code shouldBe "disk_full"
            val refused = shouldThrow<EngineCommandFailureException> { writer.refreshMemos() }.failure
            refused.category shouldBe EngineFailureCategory.STORAGE
            reader.isSyncing().first() shouldBe false
            diagnostics.events.value.single().shouldBeInstanceOf<EngineDiagnosticEvent.Rejected>().failure shouldBe
                refused
        }

        test("an unknown engine category preserves the rejection without publishing a deletion") {
            mockEvery { native.sessionDeleteMemo(any()) } throws
                EngineError.Failure(failure.copy(category = "future_error", code = "trash_marker_missing"))
            val page = trash.getDeletedMemosPagingSource()
            val refused = shouldThrow<EngineCommandFailureException> {
                writer.deleteMemo(note, MemoOperationId.mint())
            }.failure
            refused.category shouldBe EngineFailureCategory.INTERNAL
            refused.code shouldBe "trash_marker_missing"
            refused.operationId shouldBe "op"
            page.invalid shouldBe false
            alarms.cancelForMemoCalls shouldBe emptyList()
        }

        test("an empty or rejected purge cannot cancel alarms or start a media sweep") {
            val page = trash.getDeletedMemosPagingSource()
            mockEvery { native.sessionEmptyTrash(any(), any()) } throws EngineError.Failure(failure)
            shouldThrow<EngineCommandFailureException> {
                trash.clearTrash(MemoOperationId.mint())
            }.failure.code shouldBe "disk_full"
            mockEvery { native.sessionEmptyTrash(any(), any()) } returns purge()
            trash.clearTrash(MemoOperationId.mint())
            page.invalid shouldBe false
            alarms.cancelForMemoCalls shouldBe emptyList()
            media.orphanSweepCallCount shouldBe 0
        }

        test("a sweep failure cannot roll back a multi-batch purge or leave its reminders active") {
            val page = trash.getDeletedMemosPagingSource()
            media.orphanSweepFailure = IllegalStateException("media offline")
            mockEvery { native.sessionEmptyTrash(any(), any()) } returns purge(first, rest)
            trash.clearTrash(MemoOperationId.mint())
            page.invalid shouldBe true
            allAlarmsCancelled()
            media.orphanSweepCallCount shouldBe 1
        }

        test("a storage error after the first batch only retires committed alarms until retry") {
            mockEvery { native.sessionEmptyTrash(any(), any()) } returns purge(first, error = failure)
            shouldThrow<EngineCommandFailureException> {
                trash.clearTrash(MemoOperationId.mint())
            }.failure.code shouldBe "disk_full"
            retryRemaining()
        }

        test("an engine cancellation after a durable batch reaches a live caller") {
            mockEvery { native.sessionEmptyTrash(any(), any()) } returns purge(first, cancelled = true)
            shouldThrow<CancellationException> { trash.clearTrash(MemoOperationId.mint()) }
            retryRemaining()
        }

        test("caller cancellation reaches the engine without discarding already committed alarm removals") {
            coroutineScope {
                val task = launch(start = CoroutineStart.LAZY) { trash.clearTrash(MemoOperationId.mint()) }
                mockEvery { native.sessionEmptyTrash(any(), any()) } answers {
                    task.cancel()
                    check(secondArg<EmptyTrashCancellation>().isCancelled())
                    purge(first, cancelled = true)
                }
                task.start()
                task.join()
                task.isCancelled shouldBe true
            }
            retryRemaining()
        }
    }

    private suspend fun retryRemaining() {
        bus.publications.value.coreRevision shouldBe 1L
        alarms.cancelForMemoCalls shouldBe listOf("first" to setOf("a", "b"))
        media.orphanSweepCallCount shouldBe 1
        mockEvery { native.sessionEmptyTrash(any(), any()) } returns purge(rest)
        trash.clearTrash(MemoOperationId.mint())
        allAlarmsCancelled()
    }

    private fun allAlarmsCancelled() {
        alarms.cancelForMemoCalls shouldContainExactlyInAnyOrder
            listOf("first" to setOf("a", "b"), "last" to setOf("c"))
        bus.publications.value.coreRevision shouldBe 2L
    }
}

private fun batch(revision: ULong, id: String, vararg alarms: String) = StoreMemoBatchCommit(
    operationId = id,
    deleted = listOf(StoreMemoDeletedMemo(id, alarms.toList())),
    coreRevision = revision,
    eventSequence = revision,
    scopes = listOf(StoreInvalidationScope.TRASH),
    idempotentReplay = false,
)

private fun purge(vararg batches: StoreMemoBatchCommit, cancelled: Boolean = false, error: EngineFailure? = null) =
    SessionEmptyTrashResult(batches.size.toULong(), batches.toList(), false, cancelled, error)
