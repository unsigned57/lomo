package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import com.lomo.nativebridge.ActionEvidence
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ContentDigest
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.DocumentMetadata
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionBatch
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.PlatformBatchResult
import com.lomo.nativebridge.WorkspaceTarget
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class PlatformBatchRunnerTest : DataFunSpec() {
    init {
        test("given needs platform batch when driven then executor runs and completed is returned") {
            val batch =
                PlatformActionBatch(
                    schemaVersion = 1u,
                    jobId = "job-1",
                    batchId = "batch-1",
                    attempt = 1u,
                    deadlineEpochMillis = 9_000uL,
                    actions =
                    listOf(
                        PlatformAction.Stat("action-1", "cap", WorkspaceTarget.Root),
                    ),
                )
            val native =
                RecordingNativePort(
                    pollQueue =
                    ArrayDeque(
                        listOf(NativeJobStep.NeedsPlatformBatch(batch)),
                    ),
                    submitResult = NativeJobStep.Completed,
                )
            var executed = 0
            val runner =
                PlatformBatchRunner(
                    native = native,
                    executor =
                    AndroidPlatformActionExecutor(
                        access =
                        PlatformActionAccess {
                            executed += 1
                            ActionOutcome.Applied(
                                PlatformActionOutput.Stat(
                                    DocumentMetadata(
                                        target = WorkspaceTarget.Root,
                                        documentHandle = "root",
                                        kind = DocumentKind.DIRECTORY,
                                        mimeType = null,
                                        modifiedAtMs = null,
                                        evidence =
                                        ActionEvidence(
                                            length = 0uL,
                                            digest = ContentDigest.Unknown,
                                            fingerprint = "root-fingerprint",
                                        ),
                                    ),
                                ),
                            )
                        },
                        currentTimeMillis = { 1_000L },
                        readExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(),
                    ),
                )

            val terminal = runner.drive("job-1")

            terminal shouldBe NativeJobStep.Completed
            executed shouldBe 1
            native.submitCount shouldBe 1
        }

        test("given failed terminal after submit when driven then failed is returned") {
            val batch =
                PlatformActionBatch(
                    schemaVersion = 1u,
                    jobId = "job-2",
                    batchId = "batch-2",
                    attempt = 1u,
                    deadlineEpochMillis = 9_000uL,
                    actions =
                    listOf(
                        PlatformAction.Stat("action-1", "cap", WorkspaceTarget.Root),
                    ),
                )
            val failure =
                EngineFailureSnapshot(
                    category = "permission",
                    code = "saf_grant_revoked",
                    retryDisposition = "after_user_action",
                    diagnostic = "revoked",
                )
            val native =
                RecordingNativePort(
                    pollQueue =
                    ArrayDeque(
                        listOf(NativeJobStep.NeedsPlatformBatch(batch)),
                    ),
                    submitResult = NativeJobStep.Failed(failure),
                )
            val runner =
                PlatformBatchRunner(
                    native = native,
                    executor =
                    AndroidPlatformActionExecutor(
                        access =
                        PlatformActionAccess {
                            ActionOutcome.Applied(
                                PlatformActionOutput.Stat(
                                    DocumentMetadata(
                                        target = WorkspaceTarget.Root,
                                        documentHandle = "root",
                                        kind = DocumentKind.DIRECTORY,
                                        mimeType = null,
                                        modifiedAtMs = null,
                                        evidence =
                                        ActionEvidence(
                                            length = 0uL,
                                            digest = ContentDigest.Unknown,
                                            fingerprint = "root-fingerprint",
                                        ),
                                    ),
                                ),
                            )
                        },
                        currentTimeMillis = { 1_000L },
                        readExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(),
                    ),
                )

            val terminal = runner.drive("job-2")

            val failed = terminal.shouldBeInstanceOf<NativeJobStep.Failed>()
            failed.failure.code shouldBe "saf_grant_revoked"
        }

        test("given a long-running native task when driven then the driver waits instead of failing") {
            val pending = ArrayDeque<NativeJobStep>()
            repeat(200) {
                pending.addLast(
                    NativeJobStep.RunningNative(
                        taskKind = "remote-sync",
                        attempt = 1u,
                        dispatchGeneration = 1uL,
                    ),
                )
            }
            pending.addLast(NativeJobStep.Completed)
            val native = RecordingNativePort(pollQueue = pending, submitResult = NativeJobStep.Completed)
            val clock = FakeDriverClock()
            val runner = waitingRunner(native, clock)

            val terminal = runner.drive("job-native")

            terminal shouldBe NativeJobStep.Completed
            // Waiting must back off rather than spin: far fewer sleeps than polls would be needed
            // if every wait were the initial interval.
            clock.slept.isNotEmpty() shouldBe true
            clock.slept.max() shouldBe PlatformBatchRunner.MAX_POLL_INTERVAL_MILLIS
        }

        test("given a native task that never finishes when the deadline passes then it stays non-terminal") {
            val native =
                RecordingNativePort(
                    pollQueue = ArrayDeque(),
                    submitResult = NativeJobStep.Completed,
                    fallbackPoll =
                    NativeJobStep.RunningNative(
                        taskKind = "remote-sync",
                        attempt = 3u,
                        dispatchGeneration = 7uL,
                    ),
                )
            val clock = FakeDriverClock()
            val runner = waitingRunner(native, clock)

            val step = runner.drive("job-stuck")

            // Rust owns terminal authority: an unobserved job must not be reported as failed here.
            val running = step.shouldBeInstanceOf<NativeJobStep.RunningNative>()
            running.attempt shouldBe 3u
            running.dispatchGeneration shouldBe 7uL
            clock.slept.sum() shouldBe PlatformBatchRunner.MAX_WAIT_MILLIS
        }

        test("given maximum unsigned running-native values when converted then widths are preserved") {
            val converted =
                com.lomo.nativebridge.JobStep
                    .RunningNative(
                        taskKind = "remote-sync",
                        attempt = UInt.MAX_VALUE,
                        dispatchGeneration = ULong.MAX_VALUE,
                    ).toNative()

            val running = converted.shouldBeInstanceOf<NativeJobStep.RunningNative>()
            running.attempt shouldBe UInt.MAX_VALUE
            running.dispatchGeneration shouldBe ULong.MAX_VALUE
        }
    }
}

private class FakeDriverClock {
    val slept = mutableListOf<Long>()
    private var now = 0L

    fun nowMillis(): Long = now

    fun sleep(millis: Long) {
        slept += millis
        now += millis
    }
}

private fun waitingRunner(native: NativeEnginePort, clock: FakeDriverClock): PlatformBatchRunner = PlatformBatchRunner(
    native = native,
    executor =
    AndroidPlatformActionExecutor(
        access = PlatformActionAccess { error("no platform action expected") },
        currentTimeMillis = { 0L },
        readExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(),
    ),
    nowMillis = clock::nowMillis,
    sleepMillis = clock::sleep,
)

private class RecordingNativePort(
    private val pollQueue: ArrayDeque<NativeJobStep>,
    private val submitResult: NativeJobStep,
    private val fallbackPoll: NativeJobStep = NativeJobStep.Running,
) : NativeEnginePort {
    var submitCount: Int = 0
        private set

    override fun state(): NativeEngineSnapshot = NativeEngineSnapshot.Opening("job")

    override fun pollJob(jobId: String): NativeJobStep = pollQueue.removeFirstOrNull() ?: fallbackPoll

    override fun submitPlatformResult(jobId: String, result: PlatformBatchResult): NativeJobStep {
        submitCount += 1
        return submitResult
    }

    override fun close() = Unit
}
