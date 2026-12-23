package com.lomo.data.worker

import com.lomo.data.engine.sync.RemoteSyncBoundaryFailure
import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.data.engine.sync.RemoteSyncCycleStatus
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.engine.sync.RemoteSyncRetryDisposition
import com.lomo.domain.model.GitMediaSyncProvider
import kotlinx.coroutines.flow.first
import timber.log.Timber

/** The durable terminal record takes precedence over the immediate native result. */
internal class RemoteSyncRustWorkExecutor(
    private val remoteSync: RemoteSyncRepository,
    private val gitMedia: GitMediaSyncCompanion? = null,
) : RustSyncWorkExecutor {
    override suspend fun run(request: RustSyncWorkRequest): RemoteSyncRetryDisposition {
        validateRequest(request)?.let { return it }
        val gitOptions = if (request.backendKind == "git") gitMedia?.run { provider.first() } else null

        if (request.coldAudit && request.backendKind == "git") {
            return gitOptions?.let { gitMedia?.runCycle(request.workspaceRoot, it, coldAudit = true) }
                ?: RemoteSyncRetryDisposition.AfterUserAction
        }

        val leaseId = request.secretLeaseId
        if (leaseId != null) {
            probeLease(leaseId)?.let { return it }
        }

        val primary = executeCycle(request, gitOptions == GitMediaSyncProvider.GitSmallMedia)
        val media = gitOptions?.let { gitMedia?.runCycle(request.workspaceRoot, it, coldAudit = false) }
        return if (media == RemoteSyncRetryDisposition.Transient) media else primary
    }

    private fun validateRequest(request: RustSyncWorkRequest): RemoteSyncRetryDisposition? {
        val workspaceRoot = request.workspaceRoot.trim()
        if (workspaceRoot.isEmpty()) {
            Timber.e("%s blank workspace root", WORKER_UNIT)
            return RemoteSyncRetryDisposition.Never
        }
        val backendKind = request.backendKind.trim()
        if (backendKind.isEmpty()) {
            Timber.e("%s blank backend kind", WORKER_UNIT)
            return RemoteSyncRetryDisposition.Never
        }
        return null
    }

    private fun probeLease(leaseId: String): RemoteSyncRetryDisposition? {
        val trimmedLease = leaseId.trim()
        if (trimmedLease.isEmpty()) {
            Timber.e("%s blank secret lease id", WORKER_UNIT)
            return RemoteSyncRetryDisposition.Never
        }
        return try {
            // Presence check only — probe returns length, never secret bytes.
            remoteSync.probeSecretLease(trimmedLease)
            null
        } catch (failure: RemoteSyncBoundaryFailure) {
            Timber.e(
                "%s lease probe failed category=%s code=%s disposition=%s",
                WORKER_UNIT,
                failure.category,
                failure.code,
                failure.retryDisposition,
            )
            RemoteSyncRetryDisposition.fromWire(failure.retryDisposition)
        }
    }

    private fun executeCycle(request: RustSyncWorkRequest, gitSmallMedia: Boolean): RemoteSyncRetryDisposition {
        val summary =
            try {
                remoteSync.runCycle(
                    RemoteSyncCycleRequest(
                        workspaceRoot = request.workspaceRoot.trim(),
                        backendKind = if (gitSmallMedia) "git_small_media" else request.backendKind.trim(),
                        endpointUrl = request.endpointUrl,
                        identity = request.identity,
                        s3Bucket = request.s3Bucket,
                        s3Prefix = request.s3Prefix,
                        s3Region = request.s3Region,
                        gitBranch = request.gitBranch,
                        gitAuthorName = request.gitAuthorName,
                        gitAuthorEmail = request.gitAuthorEmail,
                        remoteDatasetId = request.remoteDatasetId,
                        secretLeaseId =
                        request.secretLeaseId?.run { trim().takeIf { it.isNotEmpty() } },
                        applyRemote = request.applyRemote,
                        coldAudit = request.coldAudit,
                    ),
                )
            } catch (failure: RemoteSyncBoundaryFailure) {
                Timber.e(
                    "%s runCycle boundary category=%s code=%s disposition=%s",
                    WORKER_UNIT,
                    failure.category,
                    failure.code,
                    failure.retryDisposition,
                )
                // The durable record is authoritative: a cancelled terminal outranks the
                // in-flight failure surface (e.g. cancel observed between apply pages).
                return when (durableTerminal(request)?.phase) {
                    RemoteSyncCycleStatus.PHASE_CANCELLED -> RemoteSyncRetryDisposition.Never
                    else -> RemoteSyncRetryDisposition.fromWire(failure.retryDisposition)
                }
            }
        // Post-execution durable read: the terminal record owns the real outcome. Prefer its
        // disposition; fall back to the cycle summary only when the record is unreadable.
        val terminal = durableTerminal(request)
        val disposition =
            terminal?.run { retryDisposition.takeIf(String::isNotBlank) }
                ?: summary.retryDisposition
        return RemoteSyncRetryDisposition.fromWire(disposition)
    }

    /** Terminal durable record read; `null` when unreadable or still running. */
    private fun durableTerminal(request: RustSyncWorkRequest): RemoteSyncCycleStatus? = try {
        remoteSync
            .cycleStatus(request.workspaceRoot.trim())
            .takeIf { it.hasRecord && it.phase != RemoteSyncCycleStatus.PHASE_RUNNING }
    } catch (failure: RemoteSyncBoundaryFailure) {
        Timber.w(
            "%s post-cycle status read failed category=%s code=%s",
            WORKER_UNIT,
            failure.category,
            failure.code,
        )
        // behavior-contract: silent-result-ok: the cycle's terminal record is already
        // durable in Rust; an unreadable projection degrades to the summary disposition.
        null
    }

    companion object {
        private const val WORKER_UNIT: String = "RemoteSyncRustWorkExecutor"
    }
}
