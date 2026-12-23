package com.lomo.data.engine

import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.WorkspaceFailureStage

/** The grant is revoked even when a native close fails. */
internal fun RustEngineAdapter.closeAndRevoke(token: String?, registry: CapabilityRegistry) {
    val grant = AutoCloseable { token?.let(registry::revoke) }
    grant.use { close() }
}

/** Releases a candidate that will never be published, reporting its close failure on [primary]. */
internal fun releaseCandidate(
    candidate: RustEngineAdapter,
    candidateToken: String?,
    primary: Throwable,
    capabilityRegistry: CapabilityRegistry,
) {
    runCatching { candidate.closeAndRevoke(candidateToken, capabilityRegistry) }
        .exceptionOrNull()?.let(primary::addSuppressed)
}

/** Releases an unpublished candidate before propagating its terminal activation failure. */
internal fun rejectWorkspaceCandidate(
    candidate: ManagedWorkspaceCandidate,
    failure: Throwable,
    capabilityRegistry: CapabilityRegistry,
): Nothing {
    releaseCandidate(candidate.adapter, candidate.capabilityToken, failure, capabilityRegistry)
    throw failure
}

internal fun EngineReadiness.ReadOnlyRecovery.toActivationFailure() = engineCommandFailure(
    category = category,
    code = code,
    retryDisposition = retryDisposition,
    diagnostic = diagnostic,
    stage = workspaceStage ?: WorkspaceFailureStage.OPEN,
)
