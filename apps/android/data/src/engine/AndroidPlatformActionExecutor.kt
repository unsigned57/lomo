package com.lomo.data.engine

import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ActionResult
import com.lomo.nativebridge.EngineFailure
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionBatch
import com.lomo.nativebridge.PlatformBatchResult
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService

internal fun interface PlatformActionAccess {
    /** Executes and independently verifies one Rust-authored Android capability action. */
    fun execute(action: PlatformAction): ActionOutcome

    fun refreshWorkspaceRoot(capability: String, root: String): Unit =
        error("Direct workspace replacement is unavailable for this grant")

    fun executeReadBatch(
        actions: List<PlatformAction>,
        parallel: (List<PlatformAction>) -> List<ActionResult>,
    ): List<ActionResult> = parallel(actions)
}

internal class AndroidPlatformActionExecutor(
    private val access: PlatformActionAccess,
    private val currentTimeMillis: () -> Long,
    /**
     * Shared read lane owned by the dependency graph. Independent-read batches submit to this
     * instance instead of building and tearing down a pool per call; the owner decides shutdown.
     */
    private val readExecutor: ExecutorService,
) {
    fun refreshWorkspaceRoot(capability: String, root: String) = access.refreshWorkspaceRoot(capability, root)

    fun execute(batch: PlatformActionBatch): PlatformBatchResult {
        require(batch.schemaVersion == PLATFORM_SCHEMA_VERSION) {
            "Unsupported platform batch schema: ${batch.schemaVersion}"
        }
        require(batch.attempt > 0u) { "Platform batch attempt must be non-zero" }
        require(batch.actions.size in 1..MAX_PLATFORM_ACTIONS) {
            "Platform batch must contain 1..=$MAX_PLATFORM_ACTIONS actions"
        }

        val results =
            if (currentTimeMillis().toULong() > batch.deadlineEpochMillis) {
                listOf(
                    ActionResult(
                        actionId = batch.actions.first().actionId(),
                        outcome = ActionOutcome.Failed(batchDeadlineFailure(batch.jobId)),
                    ),
                )
            } else {
                executeVerifiedPrefix(batch.actions)
            }
        return PlatformBatchResult(
            schemaVersion = batch.schemaVersion,
            jobId = batch.jobId,
            batchId = batch.batchId,
            attempt = batch.attempt,
            actionResults = results,
        )
    }

    private fun executeVerifiedPrefix(actions: List<PlatformAction>): List<ActionResult> =
        if (actions.size > 1 && actions.all { action -> action.isIndependentRead() }) {
            access.executeReadBatch(actions, ::executeIndependentReads)
        } else {
            executeSequentialPrefix(actions)
        }

    private fun executeSequentialPrefix(actions: List<PlatformAction>): List<ActionResult> {
        val results = ArrayList<ActionResult>(actions.size)
        for (action in actions) {
            val outcome = access.execute(action)
            results += ActionResult(actionId = action.actionId(), outcome = outcome)
            if (outcome is ActionOutcome.Failed) break
        }
        return results
    }

    private fun executeIndependentReads(actions: List<PlatformAction>): List<ActionResult> {
        val futures =
            readExecutor.invokeAll(
                actions.map { action ->
                    Callable {
                        ActionResult(
                            actionId = action.actionId(),
                            outcome = access.execute(action),
                        )
                    }
                },
            )
        val ordered =
            futures.map { future ->
                try {
                    future.get()
                } catch (failure: ExecutionException) {
                    throw failure.cause ?: failure
                }
            }
        return ordered.takeThroughFirstFailure()
    }
}

private fun List<ActionResult>.takeThroughFirstFailure(): List<ActionResult> {
    val failureIndex = indexOfFirst { result -> result.outcome is ActionOutcome.Failed }
    return if (failureIndex < 0) this else subList(0, failureIndex + 1)
}

private fun batchDeadlineFailure(jobId: String): EngineFailure = EngineFailure(
    category = "timeout",
    code = "platform_batch_deadline_exceeded",
    retryDisposition = "after_user_action",
    operationId = null,
    jobId = jobId,
    diagnostic = "Platform batch deadline expired before Android execution",
)

/**
 * Read-only actions carry no workspace side effects, so a batch made only of them can fan out
 * over the shared read lane and still report the ordered verified prefix; any write-capable
 * action keeps the whole batch on the sequential path.
 */
private fun PlatformAction.isIndependentRead(): Boolean = when (this) {
    is PlatformAction.Stat,
    is PlatformAction.Inspect,
    is PlatformAction.ListChildren,
    is PlatformAction.ReadToExchange,
    is PlatformAction.Read,
    -> true

    is PlatformAction.EnsureDirectory,
    is PlatformAction.WriteFromExchange,
    is PlatformAction.ArtifactWrite,
    is PlatformAction.Move,
    is PlatformAction.Delete,
    -> false
}

internal fun PlatformAction.actionId(): String = when (this) {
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

private const val PLATFORM_SCHEMA_VERSION = 1u
private const val MAX_PLATFORM_ACTIONS = 64

/** Upper bound of concurrent independent reads per batch; also the shared lane's thread count. */
internal const val MAX_PARALLEL_READS = 8
