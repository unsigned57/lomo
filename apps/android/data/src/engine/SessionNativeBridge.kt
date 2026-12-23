package com.lomo.data.engine

import com.lomo.nativebridge.SessionCreateMemoRequest
import com.lomo.nativebridge.SessionMemoRequest
import com.lomo.nativebridge.SessionPinMemoRequest
import com.lomo.nativebridge.SessionRestoreRevisionRequest
import com.lomo.nativebridge.SessionSearchOutcome
import com.lomo.nativebridge.SessionSearchRequest
import com.lomo.nativebridge.SessionStatistics
import com.lomo.nativebridge.SessionStatisticsSnapshot
import com.lomo.nativebridge.SessionTaskItem
import com.lomo.nativebridge.SessionToggleTaskRequest
import com.lomo.nativebridge.SessionUpdateMemoRequest
import com.lomo.nativebridge.StoreMemoCommit
import com.lomo.nativebridge.StoreMemoHistoryPage
import com.lomo.nativebridge.StoreReminderPlan
import com.lomo.nativebridge.SyncBackendConfigDto
import com.lomo.nativebridge.SyncCyclePlanSummaryDto

/**
 * Application-session FFI edge.
 *
 * [ManagedEngineSession] routes calls through the active [BoltFfiNativeEnginePort].
 * Rust owns dated paths and durable memo identity.
 */
internal interface SessionNativeBridge {
    fun sessionCreateMemo(
        request: SessionCreateMemoRequest,
        observer: com.lomo.nativebridge.MemoCreateObserver,
    ): StoreMemoCommit

    fun sessionUpdateMemo(request: SessionUpdateMemoRequest): StoreMemoCommit

    fun sessionDeleteMemo(request: SessionMemoRequest): StoreMemoCommit

    fun sessionPinMemo(request: SessionPinMemoRequest): StoreMemoCommit

    fun sessionSearch(request: SessionSearchRequest): SessionSearchOutcome

    fun sessionWarmupSearchIndex()

    fun sessionCheckProjectionIntegrityIfDue(): Boolean

    fun sessionListTasks(): List<SessionTaskItem>

    fun sessionListTasksLimited(limit: UInt): List<SessionTaskItem>

    fun sessionToggleTask(request: SessionToggleTaskRequest): StoreMemoCommit

    fun sessionStatistics(snapshot: SessionStatisticsSnapshot): SessionStatistics

    fun sessionListHistory(memoId: String, cursor: String?, limit: UInt): StoreMemoHistoryPage

    fun sessionRestoreMemo(request: SessionMemoRequest): StoreMemoCommit

    fun sessionRestoreRevision(request: SessionRestoreRevisionRequest): StoreMemoCommit

    fun sessionPermanentlyDeleteMemo(request: SessionMemoRequest): StoreMemoCommit

    fun sessionEmptyTrash(
        operationId: String,
        cancellation: com.lomo.nativebridge.EmptyTrashCancellation,
    ): com.lomo.nativebridge.SessionEmptyTrashResult

    fun sessionMutateReminder(request: com.lomo.nativebridge.SessionReminderAction): StoreMemoCommit?

    fun sessionReminderPlan(nowUtcMs: Long?): StoreReminderPlan

    fun sessionSnoozeReminder(opaqueId: String, interval: com.lomo.nativebridge.ReminderSnoozeInterval)

    fun sessionRecoverReminderSnooze()

    fun sessionRenderMemoPreviews(
        items: List<com.lomo.nativebridge.SessionMemoPreviewRequest>,
        schemaVersion: UInt,
    ): List<com.lomo.nativebridge.SessionMemoPreviewOutcome>

    fun syncPrivateStateRoot(workspaceRoot: String): String

    fun runColdSyncAudit(workspaceRoot: String, config: SyncBackendConfigDto, leaseId: String): SyncCyclePlanSummaryDto

    fun syncRunCycle(
        workspaceRoot: String,
        config: SyncBackendConfigDto,
        secretLeaseId: String = "",
        applyRemote: Boolean = false,
    ): SyncCyclePlanSummaryDto
}
