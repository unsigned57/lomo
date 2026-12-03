package com.lomo.data.engine

/*
 * Behavior Contract:
 * - Unit under test: AndroidPlatformActionExecutor.
 * - Owning layer: data Android capability edge.
 * - Priority tier: P0.
 * - Capability: execute a Rust-authored platform batch in order and return the longest verified
 *   action-result prefix without changing batch identity or interpreting workspace bytes.
 *
 * Scenarios:
 * - Given all seven action variants, when access verifies each side effect, then results preserve
 *   schema/job/batch/attempt and action order.
 * - Given action N fails, when execution returns, then N is the final result and N+1 is not run.
 * - Given the batch deadline is expired, when execution starts, then no platform access occurs and
 *   the first action returns a structured timeout failure.
 * - Given an unknown schema or invalid action count, when execution starts, then it fails before any
 *   side effect rather than truncating or accepting a default.
 * - Given a batch containing only independent reads, when execution starts, then reads overlap while
 *   their verified results remain in Rust-authored action order; every read kind — Stat,
 *   ListChildren, ReadToExchange and Read — is independent, and any batch mixing in a write stays
 *   sequential.
 * - Given one independent read fails, when the concurrent batch completes, then the submitted
 *   result stops at that failure as the longest verified ordered prefix.
 * - Given consecutive independent read batches, when execution runs, then every read is submitted
 *   to the one injected executor service, which stays open between batches instead of being
 *   rebuilt and torn down per call.
 *
 * Observable outcomes:
 * - Ordered accessed action ids, worker thread identity, injected-executor submission count, and
 *   PlatformBatchResult identity/outcomes.
 *
 * TDD proof:
 * - RED: compilation fails before implementation because AndroidPlatformActionExecutor and
 *   PlatformActionAccess do not exist.
 * - RED on 2026-10-09 (P-42): the three-argument constructor accepting the shared read executor
 *   does not exist yet, so the shared-lane scenario cannot compile against the per-call
 *   `Executors.newFixedThreadPool` implementation.
 *
 * Excludes:
 * - ContentResolver mechanics, exchange file streaming, Rust job advancement, and UI behavior.
 *
 * Production scope: apps/android/data/src/engine/AndroidPlatformActionExecutor.kt
 * Production scope: apps/android/data/src/di/EngineModule.kt
 *
 * Test Change Justification:
 * - Reason category: metadata-only protocol extension.
 * - Old behavior/assertion being replaced: no assertions replaced; exhaustive fixture action dispatch lacked Inspect.
 * - Why old assertion is no longer correct: the appended action must return Unknown digest as metadata evidence.
 * - Coverage preserved by: existing outcomes and concurrency locks remain; Inspect shares the independent read lane.
 * - Why this is not fitting the test to the implementation: metadata observations must not claim hashed bytes.
 * - Reason category: platform protocol contract change.
 * - Old behavior/assertion being replaced: metadata fixtures omitted the opaque document handle.
 * - Why old assertion is no longer correct: current platform metadata requires a handle for stable follow-up reads.
 * - Coverage preserved by: the existing batch ordering, failure-prefix, and deadline scenarios are unchanged.
 * - Why this is not fitting the test to the implementation: assertions still target ordered public batch results.
 * - Reason category: executor lifecycle ownership change (P-42).
 * - Old behavior/assertion being replaced: construction sites passed only access+clock because the
 *   executor built its own pool per independent-read call.
 * - Why old assertion is no longer correct: the read lane is a shared ExecutorService injected by
 *   the owner, so construction sites must supply it.
 * - Coverage preserved by: the same scenarios now run against the injected lane; the new scenario
 *   pins that two consecutive batches share it and that it is not shut down per call.
 * - Why this is not fitting the test to the implementation: the shared-lane assertion describes
 *   the required lifecycle contract (DI-owned pool), not the current per-call internals.
 * - Reason category: platform protocol contract change (parallel listing lanes).
 * - Old behavior/assertion being replaced: only homogeneous ReadToExchange batches were
 *   independent-read candidates, so ListChildren/Stat/Read always ran sequentially.
 * - Why old assertion is no longer correct: directory enumeration is provider-side read-only work
 *   Rust may batch across independent directories; the lane's contract is every action being a
 *   side-effect-free read, not a specific variant.
 * - Coverage preserved by: the ordered-prefix, failure, deadline and shared-executor scenarios are
 *   unchanged; new scenarios pin overlap, ordered failure truncation, mixed-kind eligibility and
 *   write-mixed batches staying sequential.
 * - Why this is not fitting the test to the implementation: assertions target the observable
 *   submission/ordering contract, not which actions happened to run parallel.
 */

import com.lomo.data.testing.DataFunSpec
import com.lomo.nativebridge.ActionEvidence
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ContentDigest
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.DocumentMetadata
import com.lomo.nativebridge.EngineFailure
import com.lomo.nativebridge.ExchangeArtifact
import com.lomo.nativebridge.ExpectedFingerprint
import com.lomo.nativebridge.ListingView
import com.lomo.nativebridge.MetadataPage
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionBatch
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.PlatformBatchResult
import com.lomo.nativebridge.VerifiedAbsence
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AndroidPlatformActionExecutorTest : DataFunSpec() {
    init {
        test("given all action variants when executed then batch identity and result order are preserved") {
            val accessed = mutableListOf<String>()
            val access = PlatformActionAccess { action ->
                accessed += action.actionId()
                ActionOutcome.Applied(action.output())
            }
            val executor =
                AndroidPlatformActionExecutor(
                    access = access,
                    currentTimeMillis = { 1_000L },
                    readExecutor = Executors.newSingleThreadExecutor(),
                )

            val result = executor.execute(batch(actions = allActions(), deadline = 2_000uL))

            result.schemaVersion shouldBe 1u
            result.jobId shouldBe "job-android"
            result.batchId shouldBe "batch-android"
            result.attempt shouldBe 3u
            result.actionResults.map { it.actionId } shouldContainExactly allActions().map(PlatformAction::actionId)
            accessed shouldContainExactly allActions().map(PlatformAction::actionId)
        }

        test("given action N fails when batch executes then later actions are not invoked") {
            val accessed = mutableListOf<String>()
            val access = PlatformActionAccess { action ->
                accessed += action.actionId()
                if (action.actionId() == "action-3") {
                    ActionOutcome.Failed(FAILURE)
                } else {
                    ActionOutcome.AlreadySatisfied(action.output())
                }
            }
            val executor =
                AndroidPlatformActionExecutor(
                    access = access,
                    currentTimeMillis = { 1_000L },
                    readExecutor = Executors.newSingleThreadExecutor(),
                )

            val result = executor.execute(batch(actions = allActions(), deadline = 2_000uL))

            result.actionResults.map { it.actionId } shouldContainExactly
                listOf("action-1", "action-2", "action-3")
            accessed shouldContainExactly listOf("action-1", "action-2", "action-3")
            (result.actionResults.last().outcome as ActionOutcome.Failed).failure shouldBe FAILURE
        }

        test("given expired batch when execution starts then first action fails without platform access") {
            var accessCount = 0
            val executor =
                AndroidPlatformActionExecutor(
                    access = PlatformActionAccess {
                        accessCount += 1
                        ActionOutcome.Applied(it.output())
                    },
                    currentTimeMillis = { 2_001L },
                    readExecutor = Executors.newSingleThreadExecutor(),
                )

            val result = executor.execute(batch(actions = allActions(), deadline = 2_000uL))

            accessCount shouldBe 0
            result.actionResults.map { it.actionId } shouldContainExactly listOf("action-1")
            val failure = (result.actionResults.single().outcome as ActionOutcome.Failed).failure
            failure.category shouldBe "timeout"
            failure.code shouldBe "platform_batch_deadline_exceeded"
        }

        test("given invalid schema or action count when execution starts then no side effect occurs") {
            var accessCount = 0
            val executor =
                AndroidPlatformActionExecutor(
                    access = PlatformActionAccess {
                        accessCount += 1
                        ActionOutcome.Applied(it.output())
                    },
                    currentTimeMillis = { 1_000L },
                    readExecutor = Executors.newSingleThreadExecutor(),
                )

            shouldThrow<IllegalArgumentException> {
                executor.execute(batch(actions = allActions(), deadline = 2_000uL).copy(schemaVersion = 2u))
            }
            shouldThrow<IllegalArgumentException> {
                executor.execute(batch(actions = emptyList(), deadline = 2_000uL))
            }
            accessCount shouldBe 0
        }

        test("given independent read batch when executed then reads overlap and results preserve order") {
            val entered = CountDownLatch(2)
            val release = CountDownLatch(1)
            val accessed = Collections.synchronizedList(mutableListOf<String>())
            val access =
                PlatformActionAccess { action ->
                    accessed += action.actionId()
                    entered.countDown()
                    check(release.await(2, TimeUnit.SECONDS)) { "read release timed out" }
                    ActionOutcome.Applied(action.output())
                }
            val executor =
                AndroidPlatformActionExecutor(
                    access = access,
                    currentTimeMillis = { 1_000L },
                    readExecutor = Executors.newFixedThreadPool(2),
                )
            val caller = Executors.newSingleThreadExecutor()
            val reads =
                listOf(
                    readAction("read-1", "one.md", "exchange-one"),
                    readAction("read-2", "two.md", "exchange-two"),
                )

            try {
                val result = caller.submit<PlatformBatchResult> {
                    executor.execute(batch(actions = reads, deadline = 2_000uL))
                }

                entered.await(1, TimeUnit.SECONDS) shouldBe true
                release.countDown()

                result.get(2, TimeUnit.SECONDS).actionResults.map { it.actionId } shouldContainExactly
                    listOf("read-1", "read-2")
                accessed.toSet() shouldBe setOf("read-1", "read-2")
            } finally {
                release.countDown()
                caller.shutdownNow()
            }
        }

        test("given an independent read fails when batch completes then result stops at ordered failure") {
            val reads =
                listOf(
                    readAction("read-1", "one.md", "exchange-one"),
                    readAction("read-2", "two.md", "exchange-two"),
                    readAction("read-3", "three.md", "exchange-three"),
                )
            val executor =
                AndroidPlatformActionExecutor(
                    access =
                    PlatformActionAccess { action ->
                        if (action.actionId() == "read-2") {
                            ActionOutcome.Failed(FAILURE)
                        } else {
                            ActionOutcome.Applied(action.output())
                        }
                    },
                    currentTimeMillis = { 1_000L },
                    readExecutor = Executors.newFixedThreadPool(2),
                )

            val result = executor.execute(batch(actions = reads, deadline = 2_000uL))

            result.actionResults.map { it.actionId } shouldContainExactly listOf("read-1", "read-2")
            result.actionResults.last().outcome shouldBe ActionOutcome.Failed(FAILURE)
        }

        test("given independent list-children batch when executed then pages overlap and results preserve order") {
            val entered = CountDownLatch(2)
            val release = CountDownLatch(1)
            val accessed = Collections.synchronizedList(mutableListOf<String>())
            val access =
                PlatformActionAccess { action ->
                    accessed += action.actionId()
                    entered.countDown()
                    check(release.await(2, TimeUnit.SECONDS)) { "list release timed out" }
                    ActionOutcome.Applied(action.output())
                }
            val executor =
                AndroidPlatformActionExecutor(
                    access = access,
                    currentTimeMillis = { 1_000L },
                    readExecutor = Executors.newFixedThreadPool(2),
                )
            val caller = Executors.newSingleThreadExecutor()
            val lists =
                listOf(
                    listAction("list-1", "media/bulk"),
                    listAction("list-2", "media/img"),
                )

            try {
                val result = caller.submit<PlatformBatchResult> {
                    executor.execute(batch(actions = lists, deadline = 2_000uL))
                }

                entered.await(1, TimeUnit.SECONDS) shouldBe true
                release.countDown()

                result.get(2, TimeUnit.SECONDS).actionResults.map { it.actionId } shouldContainExactly
                    listOf("list-1", "list-2")
                accessed.toSet() shouldBe setOf("list-1", "list-2")
            } finally {
                release.countDown()
                caller.shutdownNow()
            }
        }

        test("given a list-children failure when batch completes then result stops at ordered failure") {
            val lists =
                listOf(
                    listAction("list-1", "media/bulk"),
                    listAction("list-2", "media/img"),
                    listAction("list-3", ".lomo/history"),
                )
            val executor =
                AndroidPlatformActionExecutor(
                    access =
                    PlatformActionAccess { action ->
                        if (action.actionId() == "list-2") {
                            ActionOutcome.Failed(FAILURE)
                        } else {
                            ActionOutcome.Applied(action.output())
                        }
                    },
                    currentTimeMillis = { 1_000L },
                    readExecutor = Executors.newFixedThreadPool(2),
                )

            val result = executor.execute(batch(actions = lists, deadline = 2_000uL))

            result.actionResults.map { it.actionId } shouldContainExactly listOf("list-1", "list-2")
            result.actionResults.last().outcome shouldBe ActionOutcome.Failed(FAILURE)
        }

        test("given mixed independent read kinds when executed then every read runs on the injected executor") {
            val access =
                PlatformActionAccess { action ->
                    ActionOutcome.Applied(action.output())
                }
            val readExecutor = RecordingReadExecutor()
            try {
                val executor =
                    AndroidPlatformActionExecutor(
                        access = access,
                        currentTimeMillis = { 1_000L },
                        readExecutor = readExecutor,
                    )
                val reads =
                    listOf(
                        PlatformAction.Stat("stat-1", "root-capability", WorkspaceTarget.Root),
                        listAction("list-1", "media/bulk"),
                        readAction("read-1", "one.md", "exchange-one"),
                        PlatformAction.Read(
                            "read-2",
                            "root-capability",
                            "two.md",
                            ExpectedFingerprint.Absent,
                        ),
                    )

                executor.execute(batch(actions = reads, deadline = 2_000uL))

                readExecutor.submittedTaskCount.get() shouldBe 4
            } finally {
                readExecutor.shutdownNow()
            }
        }

        test("given a write mixed with reads when executed then execution stays sequential and ordered") {
            val accessed = mutableListOf<String>()
            val access =
                PlatformActionAccess { action ->
                    accessed += action.actionId()
                    ActionOutcome.Applied(action.output())
                }
            val readExecutor = RecordingReadExecutor()
            try {
                val executor =
                    AndroidPlatformActionExecutor(
                        access = access,
                        currentTimeMillis = { 1_000L },
                        readExecutor = readExecutor,
                    )
                val actions =
                    listOf(
                        listAction("list-1", "media/bulk"),
                        PlatformAction.EnsureDirectory("dir-1", "root-capability", "images"),
                        listAction("list-2", "images"),
                    )

                val result = executor.execute(batch(actions = actions, deadline = 2_000uL))

                readExecutor.submittedTaskCount.get() shouldBe 0
                accessed shouldContainExactly listOf("list-1", "dir-1", "list-2")
                result.actionResults.map { it.actionId } shouldContainExactly
                    listOf("list-1", "dir-1", "list-2")
            } finally {
                readExecutor.shutdownNow()
            }
        }

        test(
            "given consecutive independent read batches when executed then every read runs on the one injected executor",
        ) {
            val laneNames = Collections.synchronizedList(mutableListOf<String>())
            val access =
                PlatformActionAccess { action ->
                    laneNames += Thread.currentThread().name
                    ActionOutcome.Applied(action.output())
                }
            val readExecutor = RecordingReadExecutor()
            try {
                val executor =
                    AndroidPlatformActionExecutor(
                        access = access,
                        currentTimeMillis = { 1_000L },
                        readExecutor = readExecutor,
                    )

                executor.execute(batch(reads("read-1", "read-2"), deadline = 2_000uL))
                executor.execute(batch(reads("read-3", "read-4", "read-5"), deadline = 2_000uL))

                readExecutor.submittedTaskCount.get() shouldBe 5
                laneNames.toSet() shouldBe setOf("contract-read-lane")
                readExecutor.isShutdown shouldBe false
                readExecutor.isTerminated shouldBe false
            } finally {
                readExecutor.shutdownNow()
            }
        }
    }
}

/**
 * ExecutorService that records submissions so tests can prove every independent read lands on the
 * single injected lane instead of a pool rebuilt per batch.
 */
private class RecordingReadExecutor : java.util.concurrent.AbstractExecutorService() {
    private val delegate =
        Executors.newFixedThreadPool(MAX_PARALLEL_READS) { runnable ->
            Thread(runnable, "contract-read-lane")
        }
    val submittedTaskCount = java.util.concurrent.atomic.AtomicInteger()

    override fun execute(command: Runnable) {
        submittedTaskCount.incrementAndGet()
        delegate.execute(command)
    }

    override fun shutdown() = delegate.shutdown()

    override fun shutdownNow(): List<Runnable> = delegate.shutdownNow()

    override fun isShutdown(): Boolean = delegate.isShutdown

    override fun isTerminated(): Boolean = delegate.isTerminated

    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = delegate.awaitTermination(timeout, unit)
}

private val VERIFIED_EVIDENCE =
    ActionEvidence(
        length = 12uL,
        digest = ContentDigest.Verified("a".repeat(64)),
        fingerprint = "fingerprint-android",
    )

private val FAILURE =
    EngineFailure(
        category = "permission",
        code = "saf_grant_revoked",
        retryDisposition = "after_user_action",
        operationId = null,
        jobId = "job-android",
        diagnostic = "Workspace permission is no longer available",
    )

private fun batch(actions: List<PlatformAction>, deadline: ULong): PlatformActionBatch = PlatformActionBatch(
    schemaVersion = 1u,
    jobId = "job-android",
    batchId = "batch-android",
    attempt = 3u,
    deadlineEpochMillis = deadline,
    actions = actions,
)

private fun allActions(): List<PlatformAction> = listOf(
    PlatformAction.Stat("action-1", "root-capability", WorkspaceTarget.Root),
    PlatformAction.ListChildren("action-2", "root-capability", WorkspaceTarget.Root, null, 256u, ListingView.WORKSPACE),
    PlatformAction.EnsureDirectory("action-3", "root-capability", "images"),
    PlatformAction.ReadToExchange(
        "action-4",
        "root-capability",
        "memo.md",
        null,
        "exchange-read",
        ExpectedFingerprint.Absent,
    ),
    PlatformAction.WriteFromExchange(
        "action-5",
        "root-capability",
        ExchangeArtifact("exchange-write", 12uL, "a".repeat(64)),
        "memo.md",
        WriteMode.REPLACE,
        ExpectedFingerprint.Absent,
    ),
    PlatformAction.Move(
        "action-6",
        "root-capability",
        "memo.md",
        "trash/memo.md",
        ExpectedFingerprint.Match(VERIFIED_EVIDENCE),
        ExpectedFingerprint.Absent,
    ),
    PlatformAction.Delete(
        "action-7",
        "root-capability",
        "trash/memo.md",
        ExpectedFingerprint.Match(VERIFIED_EVIDENCE),
    ),
)

private fun listAction(actionId: String, directory: String): PlatformAction.ListChildren = PlatformAction.ListChildren(
    actionId = actionId,
    capabilityToken = "root-capability",
    target = WorkspaceTarget.Relative(directory),
    cursor = null,
    pageSize = 256u,
    view = ListingView.WORKSPACE,
)

private fun readAction(actionId: String, path: String, exchangeToken: String): PlatformAction.ReadToExchange =
    PlatformAction.ReadToExchange(
        actionId = actionId,
        capabilityToken = "root-capability",
        path = path,
        documentHandle = null,
        exchangeToken = exchangeToken,
        expectedSource = ExpectedFingerprint.Absent,
    )

private fun reads(vararg actionIds: String): List<PlatformAction.ReadToExchange> =
    actionIds.map { actionId -> readAction(actionId, "$actionId.md", "exchange-$actionId") }

private fun PlatformAction.actionId(): String = when (this) {
    is PlatformAction.Stat -> actionId
    is PlatformAction.Inspect -> actionId
    is PlatformAction.ListChildren -> actionId
    is PlatformAction.EnsureDirectory -> actionId
    is PlatformAction.ReadToExchange -> actionId
    is PlatformAction.Read -> actionId
    is PlatformAction.WriteFromExchange -> actionId
    is PlatformAction.ArtifactWrite -> actionId
    is PlatformAction.Move -> actionId
    is PlatformAction.Delete -> actionId
}

private fun PlatformAction.output(): PlatformActionOutput {
    fun metadata(
        target: WorkspaceTarget,
        kind: DocumentKind,
        evidence: ActionEvidence = VERIFIED_EVIDENCE,
    ): DocumentMetadata = DocumentMetadata(
        target = target,
        documentHandle = "fixture-document",
        kind = kind,
        mimeType = null,
        modifiedAtMs = null,
        evidence = evidence,
    )

    return when (this) {
        is PlatformAction.Inspect ->
            PlatformActionOutput.Stat(
                metadata(target, DocumentKind.DIRECTORY, ActionEvidence(0uL, ContentDigest.Unknown, "metadata-token")),
            )

        is PlatformAction.Stat ->
            PlatformActionOutput.Stat(metadata(target, DocumentKind.DIRECTORY))

        is PlatformAction.ListChildren ->
            PlatformActionOutput.Listed(MetadataPage(items = emptyList(), nextCursor = null))

        is PlatformAction.EnsureDirectory ->
            PlatformActionOutput.DirectoryReady(
                metadata(WorkspaceTarget.Relative(path), DocumentKind.DIRECTORY),
            )

        is PlatformAction.ReadToExchange ->
            PlatformActionOutput.ReadToExchange(
                sourceMetadata = metadata(WorkspaceTarget.Relative(path), DocumentKind.FILE),
                artifact = ExchangeArtifact(exchangeToken, 12uL, "a".repeat(64)),
            )

        is PlatformAction.Read ->
            PlatformActionOutput.Read(
                sourceMetadata =
                metadata(
                    WorkspaceTarget.Relative(path),
                    DocumentKind.FILE,
                    evidence =
                    ActionEvidence(
                        length = 0uL,
                        digest = ContentDigest.Verified("a".repeat(64)),
                        fingerprint = "fixture-fingerprint",
                    ),
                ),
                bytes = byteArrayOf(),
            )

        is PlatformAction.WriteFromExchange ->
            PlatformActionOutput.WriteComplete(
                metadata(
                    target = WorkspaceTarget.Relative(path),
                    kind = DocumentKind.FILE,
                    evidence =
                    ActionEvidence(
                        length = artifact.length,
                        digest = ContentDigest.Verified(artifact.digest),
                        fingerprint = "fingerprint-android",
                    ),
                ),
            )

        is PlatformAction.ArtifactWrite ->
            PlatformActionOutput.WriteComplete(
                metadata(
                    target = WorkspaceTarget.Relative(path),
                    kind = DocumentKind.FILE,
                    evidence =
                    ActionEvidence(
                        length = source.length,
                        digest = ContentDigest.Verified(source.digest),
                        fingerprint = "fingerprint-android",
                    ),
                ),
            )

        is PlatformAction.Move ->
            PlatformActionOutput.MoveComplete(
                metadata(WorkspaceTarget.Relative(target), DocumentKind.FILE),
            )

        is PlatformAction.Delete ->
            PlatformActionOutput.DeleteComplete(
                VerifiedAbsence(
                    target = WorkspaceTarget.Relative(path),
                    fingerprint = "deleted-fingerprint-android",
                ),
            )
    }
}
