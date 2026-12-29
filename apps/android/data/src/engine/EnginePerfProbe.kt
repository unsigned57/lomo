package com.lomo.data.engine

import android.content.Context
import android.content.Intent
import com.lomo.data.engine.media.PendingMediaStageRegistry
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val MOUNT_VERIFICATION_TIMEOUT_MS = 45_000L

internal class EnginePerfProbe(
    internal val session: ManagedEngineSession,
    internal val switchRoot: SwitchRootStorageUseCase,
    internal val capabilityRegistry: CapabilityRegistry,
    internal val platformAccess: PlatformActionAccess,
    internal val remoteSync: RemoteSyncRepository,
    internal val mediaStages: PendingMediaStageRegistry,
    internal val context: Context,
) {
    internal suspend fun execute(intent: Intent, run: String, ioDispatcher: CoroutineDispatcher): JSONObject =
        when (val op = requireNotNull(intent.getStringExtra("op")) { "perf probe requires op" }) {
            "configure" -> configure(intent, run)
            "configure_images" -> configureImages(intent, run)
            "workspace_identity" -> workspaceIdentity(run)
            "rebuild" -> rebuild(intent, run)
            "paging" -> paging(intent, run)
            "paging_prod" -> pagingProduction(intent, run)
            "search" -> search(intent, run)
            "search_prod" -> searchProduction(intent, run)
            "preview_render" -> previewRender(intent, run)
            "media_classify" -> mediaClassify(intent, run)
            "gallery_paging" -> galleryPaging(intent, run)
            "history" -> history(intent, run)
            "listchildren" -> listChildren(intent, run)
            "sync_cycle" -> syncCycle(intent, run, ioDispatcher)
            "seed_conflict" -> seedConflict(intent, run, ioDispatcher)
            "inspect_conflict" -> inspectConflict(intent, run, ioDispatcher)
            "media_sweep" -> mediaSweep(intent, run, ioDispatcher)
            "ffi" -> ffi(intent, run)
            "views" -> views(intent, run)
            "trash_cycle" -> trashCycle(intent, run)
            "media_stage" -> mediaStage(intent, run, ioDispatcher)
            "workspace_activate" -> measureWorkspace(intent, run, activate = true)
            "workspace_reconcile" -> measureWorkspace(intent, run, activate = false)
            else -> errorPayload(run, "unknown perf probe op: $op")
        }

    // A Ready engine can still be revalidating a retained read-only projection. Wait for
    // the same generation to become writable before measuring anything against its contents.
    internal suspend fun requireReadySession(): WorkspaceMount {
        val readiness = session.requestEngineStart()
        check(readiness is EngineReadiness.Ready) { "Workspace engine not ready for probe: $readiness" }
        val initial = session.mount.value
        val owner = checkNotNull(initial.authority) { "Workspace authority missing" }
        val verified = withTimeoutOrNull(MOUNT_VERIFICATION_TIMEOUT_MS) {
            session.mount.first { current ->
                val authority = current.authority
                check(
                    current.location == initial.location && authority?.generation == owner.generation &&
                        authority.workspaceId == owner.workspaceId,
                ) { "Workspace changed while waiting for verification" }
                current.freshness !is ProjectionFreshness.Revalidating || current.readiness !is EngineReadiness.Ready
            }
        }
        check(verified != null && verified.admitsProjectionWrites) {
            "Benchmark workspace not writable: ${session.mount.value}"
        }
        return verified
    }

    internal suspend fun configure(intent: Intent, run: String): JSONObject {
        val location =
            intent.getStringExtra("location")
                ?: return errorPayload(run, "configure requires --es location")
        val t0 = System.nanoTime()
        switchRoot.updateRootLocation(StorageLocation(raw = location))
        val configureMs = elapsedMs(t0)
        val mount = requireReadySession()
        check(mount.location == StorageLocation(location)) {
            "configure did not commit the requested Ready workspace: $mount"
        }
        return okPayload(run, "configure").apply {
            put("metrics", JSONObject().put("configure_ms", JSONArray().put(configureMs)))
            put(
                "facts",
                JSONObject()
                    .put("location", location)
                    .put("readiness", mount.readiness.javaClass.simpleName),
            )
        }
    }

    private suspend fun workspaceIdentity(run: String): JSONObject {
        val mount = requireReadySession()
        val authority = checkNotNull(mount.admittedAuthority)
        val facts = JSONObject()
            .put("location", checkNotNull(mount.location).raw)
            .put("workspaceId", authority.workspaceId)
        return okPayload(run, "workspace_identity").put("facts", facts)
    }

    // Use only the benchmark tree that the user-facing workspace flow already committed.
    // Resolving a relative attachment without an image directory would measure placeholders.
    private suspend fun configureImages(intent: Intent, run: String): JSONObject {
        requireReadySession()
        val location = requireNotNull(session.mount.value.location)
        require(location.raw == intent.getStringExtra("location")) { "Unexpected benchmark workspace" }
        if (session.mount.value.attachments.images != location) {
            switchRoot.updateMediaLocation(StorageAreaUpdate(StorageArea.IMAGE, location))
        }
        val mount = requireReadySession()
        check(mount.location == location && mount.attachments.images == location) {
            "Benchmark image directory did not commit"
        }
        return okPayload(run, "configure_images").put("facts", JSONObject().put("images", location.raw))
    }

    internal suspend fun rebuild(intent: Intent, run: String): JSONObject {
        requireReadySession()
        val samples = intent.probeCount("samples", 3)
        val times = JSONArray()
        var lastResult: com.lomo.nativebridge.StoreRebuildResult? = null
        repeat(samples) {
            val t0 = System.nanoTime()
            lastResult = traceEngineWork("lomoProbeRebuild") {
                session.startRebuild(REBUILD_BATCH_SIZE.toUInt())
            }
            times.put(elapsedMs(t0))
        }
        val result =
            lastResult ?: return errorPayload(run, "rebuild produced no samples")
        return okPayload(run, "rebuild").apply {
            put("metrics", JSONObject().put("reconcile_ms", times))
            put(
                "facts",
                JSONObject()
                    .put("memosIndexed", result.memosIndexed.toLong())
                    .put("fileCount", result.fileCount.toLong())
                    .put("attachmentCount", result.attachmentCount.toLong())
                    .put("highWaterRevision", result.highWaterRevision.toLong())
                    .put("rewritten", result.rewritten),
            )
        }
    }

    internal suspend fun ffi(intent: Intent, run: String): JSONObject {
        requireReadySession()
        val samples = intent.probeCount("samples", 15)
        val times = JSONArray()
        repeat(samples) {
            val t0 = System.nanoTime()
            session.renderMarkdown(FFI_BODY)
            times.put(elapsedMs(t0))
        }
        return okPayload(run, "ffi").apply {
            put("metrics", JSONObject().put("ffi_roundtrip_ms", times))
        }
    }
}
