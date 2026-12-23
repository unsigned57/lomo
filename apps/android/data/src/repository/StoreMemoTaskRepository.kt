package com.lomo.data.repository

import com.lomo.data.engine.SessionNativeBridge
import com.lomo.data.engine.store.toStoreLong
import com.lomo.data.engine.withEngineFailureConversion
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoTask
import com.lomo.domain.model.MemoTaskTarget
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoTaskRepository
import com.lomo.domain.repository.WorkspaceMutationLease
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.SessionMemoVersion
import com.lomo.nativebridge.SessionTaskItem
import com.lomo.nativebridge.SessionTaskTarget
import com.lomo.nativebridge.SessionToggleTaskRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal class StoreMemoTaskRepository(
    private val session: SessionNativeBridge,
    private val writeLease: WorkspaceMutationLease,
    private val readiness: EngineReadinessRepository,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : MemoTaskRepository {
    /**
     * A task snapshot is only a fact once the mount admits projection reads. While the engine is
     * [EngineReadiness.Opening] — or Ready but still waiting on the first verified projection —
     * "zero tasks" is undefined input, so the call waits for the mount to settle instead of
     * fabricating an empty list that the screen would latch forever. A settled mount that still
     * does not admit reads (no workspace selected, non-admitting recovery, shutdown) legitimately
     * has no readable tasks and resolves to empty.
     */
    override suspend fun listTasks(limit: Int?): List<MemoTask> {
        require(limit == null || limit > 0) { "task limit must be positive" }
        return withContext(dispatcherProvider.io) {
            val mount =
                readiness.mount.first { candidate ->
                    candidate.admitsProjectionReads || candidate.settledWithoutProjectionReads()
                }
            if (!mount.admitsProjectionReads) {
                return@withContext emptyList()
            }
            withEngineFailureConversion {
                val items =
                    if (limit != null) {
                        session.sessionListTasksLimited(limit.toUInt())
                    } else {
                        session.sessionListTasks()
                    }
                items.map { item -> item.toDomainTask() }
            }
        }
    }

    override suspend fun toggleTask(target: MemoTaskTarget) {
        val command = SessionToggleTaskRequest(
            operationId = MemoOperationId.mint().value,
            target = SessionTaskTarget(
                SessionMemoVersion(target.memoId, target.contentRevision.toULong(), target.fileFingerprint),
                target.actionSpan.startByte,
                target.actionSpan.endByte,
            ),
        )
        writeLease.withWrite {
            withContext(dispatcherProvider.io) {
                withEngineFailureConversion { session.sessionToggleTask(command) }
            }
        }
    }
}

private fun WorkspaceMount.settledWithoutProjectionReads(): Boolean =
    readiness is EngineReadiness.AwaitingWorkspaceSelection ||
        readiness is EngineReadiness.ReadOnlyRecovery ||
        readiness is EngineReadiness.ShuttingDown

private fun SessionTaskItem.toDomainTask(): MemoTask {
    require(lineIndex <= Int.MAX_VALUE.toUInt()) { "task line_index exceeds the Kotlin Int range" }
    return MemoTask(
        target = MemoTaskTarget(
            target.version.memoId,
            target.version.contentRevision.toStoreLong("task revision"),
            target.version.fileFingerprint,
            MarkdownSourceSpan(target.start, target.end),
        ),
        lineIndex = lineIndex.toInt(),
        done = done,
        text = text,
        sourcePath = sourcePath,
    )
}
