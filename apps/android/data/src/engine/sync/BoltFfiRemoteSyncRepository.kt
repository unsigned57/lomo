package com.lomo.data.engine.sync

import com.lomo.data.engine.SessionNativeBridge
import com.lomo.domain.model.RemoteSyncConflictPage
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncConflictPathStatus
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.RemoteSyncConflictResolveResult
import com.lomo.domain.model.RemoteSyncConflictSessionState
import com.lomo.nativebridge.EngineError
import com.lomo.nativebridge.syncCycleStatus
import com.lomo.nativebridge.syncIssueSecretLease
import com.lomo.nativebridge.syncListConflicts
import com.lomo.nativebridge.syncProbeBackend
import com.lomo.nativebridge.syncProbeSecretLease
import com.lomo.nativebridge.syncReadConflictArtifact
import com.lomo.nativebridge.syncRequestCancel
import com.lomo.nativebridge.syncResetControlTree
import com.lomo.nativebridge.syncResolveConflicts
import com.lomo.nativebridge.syncRevokeSecretLease
import com.lomo.nativebridge.syncWorkspaceGeneration
import com.lomo.nativebridge.SyncConflictPageDto as BridgeConflictPage
import com.lomo.nativebridge.SyncConflictPathDto as BridgeConflictPath
import com.lomo.nativebridge.SyncConflictPathStatusDto as BridgePathStatus
import com.lomo.nativebridge.SyncConflictResolutionDto as BridgeResolution
import com.lomo.nativebridge.SyncConflictResolveResultDto as BridgeResolveResult
import com.lomo.nativebridge.SyncConflictSessionStateDto as BridgeConflictSession

/** The installed engine owns the workspace session and its private control directory. */
internal class BoltFfiRemoteSyncRepository(private val engine: SessionNativeBridge) : RemoteSyncRepository {
    override fun listConflicts(workspaceRoot: String, cursor: Int, limit: Int): RemoteSyncConflictPage {
        require(cursor >= 0) { "conflict list cursor must be non-negative" }
        require(limit > 0) { "conflict list limit must be positive" }
        return withState(workspaceRoot) { root, state ->
            syncListConflicts(root, state, cursor.toUInt(), limit.toUInt()).toFacts()
        }
    }

    override fun resolveConflicts(
        workspaceRoot: String,
        expectedRevision: Long,
        resolutions: List<RemoteSyncConflictResolution>,
    ): RemoteSyncConflictResolveResult {
        require(expectedRevision >= 0) { "expected conflict revision must be non-negative" }
        require(resolutions.isNotEmpty()) { "resolution batch must be non-empty" }
        return withState(workspaceRoot) { root, state ->
            syncResolveConflicts(root, state, expectedRevision.toULong(), resolutions.map { it.toBridge() }).toFacts()
        }
    }

    override fun readArtifact(workspaceRoot: String, artifactRef: String): ByteArray {
        require(artifactRef.isNotBlank()) { "artifact ref must be non-blank" }
        return withState(workspaceRoot) { root, state -> syncReadConflictArtifact(root, state, artifactRef) }
    }

    override fun issueSecretLease(secretBytes: ByteArray, ttlMillis: Long): RemoteSyncSecretLease {
        require(secretBytes.isNotEmpty()) { "secret material must be non-empty" }
        require(ttlMillis > 0) { "secret lease TTL must be positive" }
        return mapNativeSyncFailure {
            RemoteSyncSecretLease(syncIssueSecretLease(secretBytes, ttlMillis.toULong()).leaseId)
        }
    }

    override fun probeSecretLease(leaseId: String): Int {
        require(leaseId.isNotBlank()) { "lease id must be non-blank" }
        return mapNativeSyncFailure { syncProbeSecretLease(leaseId).toInt() }
    }

    override fun revokeSecretLease(leaseId: String) {
        require(leaseId.isNotBlank()) { "lease id must be non-blank" }
        mapNativeSyncFailure { syncRevokeSecretLease(leaseId) }
    }

    override fun runCycle(request: RemoteSyncCycleRequest): RemoteSyncCyclePlanSummary {
        val root = request.workspaceRoot.trim()
        require(root.isNotEmpty()) { "workspace root must be non-blank" }
        require(request.backendKind.isNotBlank()) { "backend kind must be non-blank" }
        val config = request.toBridgeConfig()
        val lease = request.secretLeaseId.orEmpty()
        return mapNativeSyncFailure {
            val plan = if (request.coldAudit) {
                engine.runColdSyncAudit(root, config, lease)
            } else {
                engine.syncRunCycle(root, config, lease, request.applyRemote)
            }
            plan.toFacts()
        }
    }

    override fun loadWorkspaceGeneration(workspaceRoot: String): String =
        withState(workspaceRoot.trim(), ::syncWorkspaceGeneration)

    override fun resetControlTree(workspaceRoot: String) {
        withState(workspaceRoot.trim(), ::syncResetControlTree)
    }

    override fun cycleStatus(workspaceRoot: String): RemoteSyncCycleStatus =
        withState(workspaceRoot.trim(), ::syncCycleStatus).toFacts()

    override fun requestCancel(workspaceRoot: String): RemoteSyncCycleStatus =
        withState(workspaceRoot.trim(), ::syncRequestCancel).toFacts()

    override fun probeBackend(request: RemoteSyncCycleRequest): RemoteSyncBackendProbe {
        require(request.backendKind.isNotBlank()) { "backend kind must be non-blank" }
        return withState(request.workspaceRoot.trim()) { root, state ->
            syncProbeBackend(root, state, request.toBridgeConfig(), request.secretLeaseId.orEmpty()).toFacts()
        }
    }

    private inline fun <T> withState(root: String, action: (String, String) -> T): T {
        require(root.isNotBlank()) { "workspace root must be non-blank" }
        return mapNativeSyncFailure { action(root, engine.syncPrivateStateRoot(root)) }
    }
}

internal inline fun <T> mapNativeSyncFailure(block: () -> T): T = try {
    block()
} catch (error: EngineError.Failure) {
    val failure = error.failure
    throw RemoteSyncBoundaryFailure(
        category = failure.category,
        code = failure.code,
        retryDisposition = failure.retryDisposition,
        diagnostic = failure.diagnostic,
        operationId = failure.operationId,
        jobId = failure.jobId,
    ).also { mapped -> mapped.initCause(error) }
}

private fun BridgeConflictPage.toFacts(): RemoteSyncConflictPage = RemoteSyncConflictPage(
    session = session.toFacts(),
    sessionId = sessionId,
    conflictRevision = conflictRevision.toLong(),
    items = items.map { it.toFacts() },
    nextCursor = nextCursor?.toInt(),
)

private fun BridgeConflictSession.toFacts(): RemoteSyncConflictSessionState = when (this) {
    BridgeConflictSession.ABSENT -> RemoteSyncConflictSessionState.Absent
    BridgeConflictSession.PRESENT -> RemoteSyncConflictSessionState.Present
}

private fun BridgeConflictPath.toFacts(): RemoteSyncConflictPath = RemoteSyncConflictPath(
    path = path,
    kind = kind,
    localDigest = localDigest,
    remoteDigest = remoteDigest,
    baselineDigest = baselineDigest,
    remoteTokenPresent = remoteTokenPresent,
    localArtifactRef = localArtifactRef,
    remoteArtifactRef = remoteArtifactRef,
    baselineArtifactRef = baselineArtifactRef,
    status = status.toFacts(),
)

private fun BridgePathStatus.toFacts(): RemoteSyncConflictPathStatus = when (this) {
    BridgePathStatus.OPEN -> RemoteSyncConflictPathStatus.Open
    BridgePathStatus.RESOLVED_KEEP_LOCAL -> RemoteSyncConflictPathStatus.ResolvedKeepLocal
    BridgePathStatus.RESOLVED_KEEP_REMOTE -> RemoteSyncConflictPathStatus.ResolvedKeepRemote
    BridgePathStatus.RESOLVED_MERGED -> RemoteSyncConflictPathStatus.ResolvedMerged
    BridgePathStatus.SKIPPED_FOR_NOW -> RemoteSyncConflictPathStatus.SkippedForNow
}

private fun RemoteSyncConflictResolution.toBridge(): BridgeResolution = BridgeResolution(
    path = path,
    kind = kind,
    mergedBody = mergedBody,
)

private fun BridgeResolveResult.toFacts(): RemoteSyncConflictResolveResult = RemoteSyncConflictResolveResult(
    sessionId = sessionId,
    conflictRevision = conflictRevision.toLong(),
    appliedPaths = appliedPaths,
)
