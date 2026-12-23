package com.lomo.data.engine

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.lomo.data.engine.store.StoreInvalidationScope
import com.lomo.data.repository.StoreInvalidationBus
import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk

class RustEngineAdapterTest : DataFunSpec() {
    init {
        test("given a native LAN store commit when the received item is committed then paging invalidates") {
            val invalidation = StoreInvalidationBus()
            val paging = AdapterProjectionPagingSource()
            invalidation.register(paging)
            val native = FakeNativeEnginePort(NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL))
            native.lanReceivedItemCommit =
                com.lomo.nativebridge.StoreMemoCommit(
                    operationId = "lan-item",
                    memoId = "memo-received",
                    coreRevision = 1uL,
                    eventSequence = 1uL,
                    contentRevision = 1uL,
                    fileFingerprint = "fp",
                    scopes = listOf(
                        com.lomo.nativebridge.StoreInvalidationScope.MEMO_LIST,
                        com.lomo.nativebridge.StoreInvalidationScope.STATS,
                    ),
                    idempotentReplay = false,
                )
            val adapter = testRustEngineAdapter(native, invalidation = invalidation)

            adapter.commitReceivedLanItem("batch-1", 0u, 1_700_000_000_000).memoId shouldBe "memo-received"

            paging.invalid shouldBe true
            invalidation.publications.value.coreRevision shouldBe 1L
            invalidation.publications.value.eventSequence shouldBe 1L
            invalidation.publications.value.scopes shouldContainExactly
                setOf(StoreInvalidationScope.MemoList, StoreInvalidationScope.Stats)
            adapter.close()
        }

        test("given foreground resnapshot and repeated close then state reloads and the port closes once") {
            val native = FakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection)
            val adapter = testRustEngineAdapter(native)
            adapter.readiness.value shouldBe EngineReadiness.AwaitingWorkspaceSelection
            native.snapshot = NativeEngineSnapshot.Ready(coreRevision = 2uL, eventSequence = 3uL)

            adapter.resnapshot()
            adapter.close()
            adapter.close()

            adapter.readiness.value shouldBe EngineReadiness.Ready
            native.portCloseCount shouldBe 1
        }

        test("given opening bootstrap when platform runner completes then Ready is published") {
            val native =
                FakeNativeEnginePort(NativeEngineSnapshot.Opening(jobId = "job-bootstrap")).apply {
                    onPoll = {
                        snapshot = NativeEngineSnapshot.Ready(coreRevision = 0uL, eventSequence = 1uL)
                    }
                }
            val adapter = testRustEngineAdapter(native)
            adapter.readiness.value shouldBe EngineReadiness.Ready
            adapter.close()
        }

        test("given state read failure during acquisition then native port closes exactly once") {
            val native =
                FakeNativeEnginePort(NativeEngineSnapshot.AwaitingWorkspaceSelection).apply {
                    stateFailure = IllegalStateException("state failed")
                    closeFailure = IllegalStateException("close failed")
                }

            val error =
                io.kotest.assertions.throwables.shouldThrow<IllegalStateException> {
                    testRustEngineAdapter(native)
                }

            error.message shouldBe "state failed"
            error.suppressed.single().message shouldBe "close failed"
            native.portCloseCount shouldBe 1
        }

        test("given bootstrap drive failure during acquisition then native port closes exactly once") {
            val native =
                FakeNativeEnginePort(NativeEngineSnapshot.Opening(jobId = "job-bootstrap")).apply {
                    onPoll = { error("bootstrap drive failed") }
                }

            val error =
                io.kotest.assertions.throwables.shouldThrow<IllegalStateException> {
                    testRustEngineAdapter(native)
                }

            error.message shouldBe "bootstrap drive failed"
            native.portCloseCount shouldBe 1
        }

        test("given state read failure after Ready when resnapshot is requested then readiness fails closed") {
            val native = FakeNativeEnginePort(NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL))
            val adapter = testRustEngineAdapter(native)
            adapter.readiness.value shouldBe EngineReadiness.Ready
            native.stateFailure = IllegalStateException("engine handle vanished")

            adapter.resnapshot()

            val recovery = adapter.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
            recovery.code shouldBe "engine_state_unavailable"
            recovery.diagnostic shouldContain "engine handle vanished"
            adapter.close()
        }

        test("given the native media sweep refuses when the adapter sweeps then the rejection stays typed") {
            val native = FakeNativeEnginePort(NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL))
            native.mediaSweepFailure =
                com.lomo.nativebridge.EngineError.Failure(
                    com.lomo.nativebridge.EngineFailure(
                        category = "storage",
                        code = "media_sweep_io",
                        retryDisposition = "never",
                        operationId = null,
                        jobId = null,
                        diagnostic = "sweep stat failed",
                    ),
                )
            val adapter = testRustEngineAdapter(native)

            val error =
                io.kotest.assertions.throwables.shouldThrow<com.lomo.domain.model.EngineCommandFailureException> {
                    adapter.sessionMediaOrphanSweep(
                        nowMs = null,
                        recoveryWindowMs = 0uL,
                        externalDrafts = emptyList(),
                    )
                }

            error.failure.code shouldBe "media_sweep_io"
            error.failure.category shouldBe EngineFailureCategory.STORAGE
            error.message.orEmpty() shouldContain "media_sweep_io"
            adapter.close()
        }

        test("given an unknown failure category when the snapshot decodes then readiness fails closed") {
            val native = FakeNativeEnginePort(NativeEngineSnapshot.Ready(coreRevision = 1uL, eventSequence = 1uL))
            val adapter = testRustEngineAdapter(native)
            native.snapshot =
                NativeEngineSnapshot.ReadOnlyRecovery(
                    EngineFailureSnapshot(
                        category = "quantum_flux",
                        code = "unknown",
                        retryDisposition = "after_user_action",
                        diagnostic = "unmapped",
                    ),
                )

            adapter.resnapshot()

            val recovery = adapter.readiness.value.shouldBeInstanceOf<EngineReadiness.ReadOnlyRecovery>()
            recovery.code shouldBe "engine_state_unavailable"
            recovery.diagnostic shouldContain "quantum_flux"
            adapter.close()
        }
    }
}

private class FakeNativeEnginePort(initialSnapshot: NativeEngineSnapshot) :
    WorkspaceNativeEnginePort by mockk<WorkspaceNativeEnginePort>() {
    var lanReceivedItemCommit: com.lomo.nativebridge.StoreMemoCommit? = null

    override fun commitReceivedLanItem(
        batchId: String,
        itemIndex: UInt,
        nowMs: Long,
    ): com.lomo.nativebridge.StoreMemoCommit = lanReceivedItemCommit ?: error("LAN not expected")

    var mediaSweepFailure: com.lomo.nativebridge.EngineError.Failure? = null

    override fun sessionMediaOrphanSweep(
        nowMs: ULong?,
        recoveryWindowMs: ULong,
        externalDrafts: List<com.lomo.nativebridge.SessionDraftGuardDto>,
    ): com.lomo.nativebridge.SessionMediaSweepReportDto {
        mediaSweepFailure?.let { throw it }
        return com.lomo.nativebridge.SessionMediaSweepReportDto(
            candidates = 0uL,
            protections = emptyList(),
            movedToTrash = emptyList(),
            permanentlyDeletedDigests = emptyList(),
            keptLive = 0uL,
            failures = emptyList(),
        )
    }

    var snapshot: NativeEngineSnapshot = initialSnapshot
    var portCloseCount: Int = 0
    var onPoll: (() -> Unit)? = null
    var stateFailure: Throwable? = null

    override fun state(): NativeEngineSnapshot {
        stateFailure?.let { throw it }
        return snapshot
    }

    override fun pollJob(jobId: String): NativeJobStep {
        checkNotNull(onPoll).invoke()
        return NativeJobStep.Completed
    }

    var closeFailure: Throwable? = null

    override fun close() {
        portCloseCount += 1
        closeFailure?.let { throw it }
    }
}

private class AdapterProjectionPagingSource : PagingSource<Int, String>() {
    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, String> =
        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)

    override fun getRefreshKey(state: PagingState<Int, String>): Int? = null
}
