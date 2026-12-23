package com.lomo.data.engine

import com.lomo.data.source.isContentStorageUri
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.MediaDirectoryChange
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceRootTransition
import com.lomo.domain.model.WorkspaceRootTransitionPhase
import com.lomo.domain.repository.DirectorySettingsRepository
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * The only owner of an acquired-but-not-yet-committed workspace candidate.
 *
 * A candidate keeps its native adapter, workspace selection, capability token and projection
 * baseline together. This prevents the lifecycle owner from accidentally promoting an adapter with
 * a token or projection revision belonging to another selection.
 */
internal data class ManagedWorkspaceCandidate(
    val adapter: RustEngineAdapter,
    val selection: NativeWorkspaceSelection?,
    val projectionRevision: ULong?,
    val projectionVerified: Boolean,
    val configuredAttachments: com.lomo.domain.model.WorkspaceAttachmentDirectories =
        com.lomo.domain.model.WorkspaceAttachmentDirectories(),
    val manualAttachments: com.lomo.domain.model.WorkspaceAttachmentDirectories =
        com.lomo.domain.model.WorkspaceAttachmentDirectories(),
) {
    init {
        if (selection == null) {
            require(projectionRevision == null) {
                "Bootstrap candidate cannot carry a workspace projection revision"
            }
        } else {
            requireNotNull(projectionRevision) {
                "Workspace candidate must carry its projection revision"
            }
        }
    }

    val capabilityToken: String? get() = selection?.capabilityToken
    val workspaceId: String? get() = selection?.run { stableWorkspaceId.value }

    companion object {
        fun bootstrap(adapter: RustEngineAdapter): ManagedWorkspaceCandidate = ManagedWorkspaceCandidate(
            adapter = adapter,
            selection = null,
            projectionRevision = null,
            projectionVerified = false,
        )
    }
}

/**
 * Inputs the session forwards verbatim into every workspace-candidate open. The capability
 * registry stays session-owned so grant registration and token revoke share one instance.
 */
internal data class CandidateOpenContext(
    val filesDir: File,
    val openAdapter: (NativeEngineOpenRequest) -> RustEngineAdapter,
    val sessionDateFormat: suspend () -> String,
)

/**
 * Opens and prepares a workspace candidate without changing the active session authority.
 *
 * Capability registration, projection inspection and candidate cleanup belong here so every
 * acquisition path has the same failure semantics before [ManagedEngineSession] reaches promotion.
 * Rust owns reconciliation. Explicit switches require verification before promotion; cold restore
 * may promote a readable retained projection while the session schedules revalidation.
 */
internal class WorkspaceCandidatePreparer(
    private val context: CandidateOpenContext,
    private val capabilityRegistry: CapabilityRegistry,
) {
    fun openBootstrap(): ManagedWorkspaceCandidate = ManagedWorkspaceCandidate.bootstrap(
        context.openAdapter(NativeEngineOpenRequest.forAppFilesDir(context.filesDir)),
    )

    /** A pending first selection may resume. A later selection always supersedes a stale restore. */
    suspend fun restore(
        directories: DirectorySettingsRepository,
        retryDelay: suspend (Long) -> Unit,
        canRetry: () -> Boolean,
        onRecovery: (EngineReadiness.ReadOnlyRecovery) -> Unit,
        install: (ManagedWorkspaceCandidate, StorageLocation) -> Unit,
    ) {
        var retryLocation: StorageLocation? = null
        try {
            val pending = directories.pendingRootTransition()
            if (pending != null && pending.previous == null && pending.mediaChange == null &&
                directories.currentRootLocation() == null
            ) {
                val root = pending.candidate
                retryLocation = root
                val prepared = retryColdStartSaf(isContentStorageUri(root.raw), retryDelay, canRetry) {
                    prepare(root, directories.mediaRootsFor(null))
                }
                commitInitialSelection(directories, pending, prepared)
                install(prepared, root)
                return
            }
            val root = directories.recoverRootLocation()?.takeIf { it.raw.isNotBlank() } ?: return
            retryLocation = root
            if (directories.currentRootLocation() != root || directories.pendingRootTransition() != null) return
            val mediaRoots = directories.mediaRootsFor(null)
            retryColdStartSaf(isContentStorageUri(root.raw), retryDelay, canRetry) {
                install(prepare(root, mediaRoots, allowRetainedProjection = true), root)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val recovery = recoveryFromThrowable(failure)
            onRecovery(if (retryLocation == null) recovery else recovery.copy(retryLocation = retryLocation))
        }
    }

    private suspend fun commitInitialSelection(
        directories: DirectorySettingsRepository,
        pending: WorkspaceRootTransition,
        prepared: ManagedWorkspaceCandidate,
    ) {
        var committed = false
        AutoCloseable {
            if (!committed) prepared.adapter.closeAndRevoke(prepared.capabilityToken, capabilityRegistry)
        }.use {
            if (pending.phase == WorkspaceRootTransitionPhase.PREPARED) {
                directories.markRootTransitionActivated(pending.id)
            }
            directories.commitRootTransition(pending.id)
            committed = true
        }
    }

    suspend fun prepare(
        location: StorageLocation,
        mediaRoots: Map<String, String> = emptyMap(),
        allowRetainedProjection: Boolean = false,
    ): ManagedWorkspaceCandidate {
        val selection = selectionFor(location)
        val candidate = openWorkspaceAdapter(selection, mediaRoots)
        return try {
            candidate.requireReady()
            val yearly = candidate.usesYearlyFolders()
            if (yearly) capabilityRegistry.setYearlyLayout(selection.capabilityToken, yearly = true)
            val projectionRevision =
                if (!allowRetainedProjection && !candidate.sessionProjectionVerified) {
                    candidate.startRebuild(64u).highWaterRevision
                } else {
                    requireNotNull(candidate.sessionProjectionRevision) {
                        "Workspace session open completed without a projection revision"
                    }
                }
            candidate.resnapshot()
            candidate.requireReady()
            val manualAttachments = com.lomo.domain.model.WorkspaceAttachmentDirectories(
                images = mediaRoots["images"]?.let(::StorageLocation),
                recordings = mediaRoots["voice"]?.let(::StorageLocation),
            )
            ManagedWorkspaceCandidate(
                adapter = candidate,
                selection = selection,
                projectionRevision = projectionRevision,
                projectionVerified = !allowRetainedProjection || candidate.sessionProjectionVerified,
                configuredAttachments = if (yearly) {
                    com.lomo.domain.model.WorkspaceAttachmentDirectories(location, location, yearly = true)
                } else {
                    manualAttachments
                },
                manualAttachments = manualAttachments,
            )
        } catch (error: Exception) {
            releaseCandidate(candidate, selection.capabilityToken, error, capabilityRegistry)
            throw error
        }
    }

    private fun RustEngineAdapter.requireReady() {
        val current = readiness.value
        if (current !is EngineReadiness.Ready) {
            throw workspaceOpenRecovery(current).toActivationFailure()
        }
    }

    suspend fun rebuildProjectionForRecovery(
        location: StorageLocation,
        batchSize: UInt,
        mediaRoots: Map<String, String> = emptyMap(),
    ): com.lomo.nativebridge.StoreRebuildResult {
        val selection = selectionFor(location)
        val repairAdapter = openWorkspaceAdapter(selection, mediaRoots)
        return AutoCloseable { repairAdapter.closeAndRevoke(selection.capabilityToken, capabilityRegistry) }.use {
            if (repairAdapter.usesYearlyFolders()) {
                capabilityRegistry.setYearlyLayout(selection.capabilityToken, yearly = true)
            }
            repairAdapter.startRebuild(batchSize)
        }
    }

    private fun selectionFor(location: StorageLocation): NativeWorkspaceSelection {
        val raw = location.raw.trim()
        return if (isContentStorageUri(raw)) {
            NativeWorkspaceSelection.Saf(capabilityRegistry.register(treeUri = raw))
        } else {
            NativeWorkspaceSelection.Direct(capabilityRegistry.registerDirect(rootPath = File(raw)))
        }
    }

    private suspend fun openWorkspaceAdapter(
        selection: NativeWorkspaceSelection,
        mediaRoots: Map<String, String>,
    ): RustEngineAdapter {
        val stageRoot = File(context.filesDir, com.lomo.data.engine.media.HOST_MEDIA_STAGE_ROOT_NAME)
        return try {
            val token = selection.capabilityToken
            capabilityRegistry.bindMediaRoots(token, mediaRoots)
            val request = NativeEngineOpenRequest.forAppFilesDir(context.filesDir).copy(
                workspace = selection,
                mediaStageRoot = stageRoot,
                dateFormat = context.sessionDateFormat(),
            )
            // Native open replays pending transactions before the committed layout can be queried.
            capabilityRegistry.withYearlyDestinations(token) { context.openAdapter(request) }
        } catch (failure: Exception) {
            capabilityRegistry.revoke(selection.capabilityToken)
            throw failure
        }
    }
}

internal suspend fun <T> retryColdStartSaf(
    isSaf: Boolean,
    retryDelay: suspend (Long) -> Unit,
    canRetry: () -> Boolean,
    operation: suspend () -> T,
): T {
    var attempt = 0
    while (true) {
        try {
            return operation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val recovery = recoveryFromThrowable(failure)
            val transient =
                recovery.retryDisposition == EngineRetryDisposition.TRANSIENT ||
                    recovery.code in TRANSIENT_SAF_COLD_START_CODES
            if (!isSaf || attempt >= COLD_START_SAF_RETRY_DELAYS_MS.size || !transient || !canRetry()) {
                throw failure
            }
            retryDelay(COLD_START_SAF_RETRY_DELAYS_MS[attempt])
            attempt += 1
        }
    }
}

private val COLD_START_SAF_RETRY_DELAYS_MS = longArrayOf(150L, 350L)
private val TRANSIENT_SAF_COLD_START_CODES = setOf(
    "metadata_enumeration_loading",
    "metadata_enumeration_incomplete",
    "platform_provider_disconnected",
    "platform_io_error",
    "workspace_probe_incomplete",
)

internal suspend fun DirectorySettingsRepository.mediaRootsFor(change: MediaDirectoryChange?): Map<String, String> =
    buildMap {
        currentLocation(StorageArea.IMAGE)?.let { put("images", it.raw) }
        currentLocation(StorageArea.VOICE)?.let { put("voice", it.raw) }
        if (change != null) {
            val namespace = when (change.area) {
                StorageArea.IMAGE -> "images"

                StorageArea.VOICE -> "voice"

                StorageArea.ROOT, StorageArea.SYNC_INBOX ->
                    error("Invalid media transition area")
            }
            val candidate = change.candidate
            if (candidate == null) remove(namespace) else put(namespace, candidate.raw)
        }
    }
