package com.lomo.data.engine

import android.content.Intent
import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.domain.model.RemoteSyncConflictPathStatus
import com.lomo.domain.model.RemoteSyncConflictSessionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The host puts one divergent document on a fresh loopback WebDAV server. */
internal suspend fun EnginePerfProbe.seedConflict(
    intent: Intent,
    run: String,
    ioDispatcher: CoroutineDispatcher,
): JSONObject = withContext(ioDispatcher) {
    val workspace = requireNotNull(intent.getStringExtra("workspace"))
    val fixture = prepareDirectFixture(workspace, DirectProbeCorpus.Conflicts, ioDispatcher)
    val port = requireNotNull(intent.getStringExtra("port")).toInt()
    require(port in 1..UShort.MAX_VALUE.toInt())
    val secret = requireNotNull(intent.getStringExtra("secret"))
    val lease = remoteSync.issueSecretLease(secret.toByteArray(Charsets.UTF_8), SECRET_LEASE_TTL_MS)
    try {
        val request = RemoteSyncCycleRequest(
            workspaceRoot = workspace,
            backendKind = "webdav",
            endpointUrl = "http://127.0.0.1:$port/dav/",
            identity = requireNotNull(intent.getStringExtra("identity")),
            secretLeaseId = lease.leaseId,
            remoteDatasetId = "lomo-conflict-fixture",
        )
        session.withMountedWorkspace(fixture) {
            remoteSync.resetControlTree(workspace)
            val cycle = remoteSync.runCycle(request)
            check(cycle.openConflictCount == 1 && cycle.ensureAbsentCount == 0 && cycle.holdCount == 0) {
                "Expected one conflict and no holds or deletions"
            }
            okPayload(run, "seed_conflict").put("facts", openConflict(workspace))
        }
    } finally {
        remoteSync.revokeSecretLease(lease.leaseId)
    }
}

/** Read the durable conflict again after closing the dialog, without running another cycle. */
internal suspend fun EnginePerfProbe.inspectConflict(
    intent: Intent,
    run: String,
    ioDispatcher: CoroutineDispatcher,
): JSONObject = withContext(ioDispatcher) {
    val workspace = requireNotNull(intent.getStringExtra("workspace"))
    val fixture = prepareDirectFixture(workspace, DirectProbeCorpus.Conflicts, ioDispatcher)
    session.withMountedWorkspace(fixture) {
        okPayload(run, "inspect_conflict").put("facts", openConflict(workspace))
    }
}

private fun EnginePerfProbe.openConflict(workspace: String): JSONObject {
    val page = remoteSync.listConflicts(workspace, cursor = 0, limit = 2)
    check(page.session == RemoteSyncConflictSessionState.Present && page.nextCursor == null)
    val file = page.items.single()
    check(file.status == RemoteSyncConflictPathStatus.Open && file.isMarkdown)
    val local = remoteSync.readArtifact(workspace, checkNotNull(file.localArtifactRef))
    val remote = remoteSync.readArtifact(workspace, checkNotNull(file.remoteArtifactRef))
    check(!local.contentEquals(remote))
    return JSONObject()
        .put("sessionId", page.sessionId)
        .put("conflictRevision", page.conflictRevision)
        .put("path", file.path)
        .put("localSha256", local.sha256Hex())
        .put("remoteSha256", remote.sha256Hex())
}
