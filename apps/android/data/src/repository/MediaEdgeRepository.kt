package com.lomo.data.repository

import android.content.Context
import androidx.core.net.toUri
import com.lomo.data.engine.PlatformActionAccessException
import com.lomo.data.engine.isValidWorkspacePath
import com.lomo.data.engine.media.MediaPort
import com.lomo.data.engine.media.MediaPromotePlan
import com.lomo.data.engine.media.MediaSourceKind
import com.lomo.data.engine.media.MediaStageOwnerKind
import com.lomo.data.engine.media.MediaStageRootProvider
import com.lomo.data.engine.media.MediaSweepDraftGuard
import com.lomo.data.engine.media.PendingMediaStageRegistry
import com.lomo.data.source.MediaStorageSelection
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.DraftMediaReconciliation
import com.lomo.domain.model.DraftStagedMediaRef
import com.lomo.domain.model.ImageLocationIndex
import com.lomo.domain.model.ImageLocationQuery
import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoCreateDraftRepository
import com.lomo.domain.repository.MemoEditDraftRepository
import com.lomo.domain.repository.WorkspaceMutationLease
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files

/**
 * Production media edge after P4-10A: Android URI/temp + path-only [MediaPort] owner.
 *
 * D4 import/recording law: importImage and finalizeVoiceCapture = stage+verify only.
 * Staged facts are held in [PendingMediaStageRegistry] until memo save promotes under
 * the same operation-id via `create or update`; there is no standalone
 * workspace promote on production import, inbox, or recording paths.
 *
 * D8: sync recorders never observe staged media. Committed upsert is emitted only after
 * memo-bound promote succeeds (see [StoreMemoMutationRepository]).
 *
 * Identity/digest/mime/stage/orphan live in Rust. Kotlin never invents filenames from content hashes.
 * Magic validation is sole Rust stage authority (no Kotlin pre-filter dual owner).
 *
 * Draft discard releases claims in the stage ledger. Committed media belongs to the orphan sweep.
 */
data class MediaEdgeRepositoryDependencies(
    val context: Context,
    val indexImages: suspend (MediaStorageSelection) -> ImageLocationIndex,
    val mediaPort: MediaPort,
    /** Engine-installed workspace; committed media facts are scoped to it. */
    val workspaceMount: StateFlow<WorkspaceMount>,
    val committedLocation: (String) -> StorageLocation?,
    val committedLocationBatch: ((Collection<String>) -> Map<String, StorageLocation?>)? = null,
    val stageRoot: MediaStageRootProvider,
    val writeLease: WorkspaceMutationLease,
    val createDraftRepository: MemoCreateDraftRepository,
    val editDraftRepository: MemoEditDraftRepository,
)

data class MediaEdgeRepositoryLimits(
    val clockMs: () -> Long = { System.currentTimeMillis() },
    val recoveryWindowMs: Long = MediaEdgeRepository.DEFAULT_RECOVERY_WINDOW_MS,
    val maxStageBytes: Long = MediaEdgeRepository.DEFAULT_MAX_STAGE_BYTES,
)

class MediaEdgeRepository
constructor(
    dependencies: MediaEdgeRepositoryDependencies,
    private val pendingStages: PendingMediaStageRegistry,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    limits: MediaEdgeRepositoryLimits = MediaEdgeRepositoryLimits(),
) : MediaRepository,
    CommittedMediaLocationSink {
    private val context: Context = dependencies.context
    private val indexImages = dependencies.indexImages
    private val mediaPort: MediaPort = dependencies.mediaPort
    private val committedLocation = dependencies.committedLocation
    private val committedLocationBatch = dependencies.committedLocationBatch
    private val stageRoot: MediaStageRootProvider = dependencies.stageRoot
    private val writeLease: WorkspaceMutationLease = dependencies.writeLease
    private val createDraftRepository: MemoCreateDraftRepository = dependencies.createDraftRepository
    private val editDraftRepository: MemoEditDraftRepository = dependencies.editDraftRepository
    private val clockMs: () -> Long = limits.clockMs
    private val recoveryWindowMs: Long = limits.recoveryWindowMs
    private val maxStageBytes: Long = limits.maxStageBytes

    private val workspaceMount: StateFlow<WorkspaceMount> = dependencies.workspaceMount

    private val committedMedia =
        MutableStateFlow(
            CommittedMediaLocations(
                workspace = null,
                generation = null,
                entries = emptyMap(),
            ),
        )

    private val inventoryRefresh = MutableStateFlow(0L)
    private val lookupFailure = MutableStateFlow<Pair<MediaInventoryRequest, ImageLocationSnapshot.Unavailable>?>(null)

    private val mediaSelections: Flow<MediaInventoryRequest> = workspaceMount
        .map(WorkspaceMount::mediaInventoryRequest)
        .distinctUntilChanged()

    /**
     * Applies an entry change under the installed workspace. Entries recorded under another
     * workspace are not carried over: their keys are relative to a different tree.
     */
    private fun updateCommittedEntries(
        preview: MediaEntryId? = null,
        promoted: Set<MediaEntryId> = emptySet(),
        transform: (Map<MediaEntryId, MediaImageDescriptor>) -> Map<MediaEntryId, MediaImageDescriptor>,
    ) {
        committedMedia.update { current ->
            val mount = workspaceMount.value
            val workspace = mount.location
            val generation = mount.mediaGeneration()
            val previews = (current.previewsFor(workspace) + listOfNotNull(preview)) - promoted
            val updated = transform(current.entriesFor(workspace, generation))
            CommittedMediaLocations(
                workspace = workspace,
                generation = generation,
                entries = if (updated.size <= MAX_RECENT_IMAGE_RECEIPTS) {
                    updated
                } else {
                    updated.entries.toList().takeLast(MAX_RECENT_IMAGE_RECEIPTS)
                        .associate { it.toPair() } + updated.filterKeys { it in previews }
                },
                previews = previews.intersect(updated.keys),
            )
        }
    }

    override suspend fun importImage(source: StorageLocation, draftId: DraftId): StorageLocation = mediaWrite {
        val mediaRoot = stageRoot.requireRoot()
        checkNotNull(workspaceMount.value.attachments.images) { "Select an image directory" }
        val stagePrep = prepareStageSource(source.raw)
        val stageSourcePath = stagePrep.path
        val cleanupTemp = stagePrep.cleanupTemp
        try {
            val staged =
                mediaPort.stageMedia(
                    mediaRoot = mediaRoot,
                    sourceKind = stagePrep.kind,
                    sourcePath = stageSourcePath,
                    humanNameHint = stagePrep.humanHint,
                )
            // Durable draft lease: the importing draft owns the staged bytes until submit/discard.
            if (!staged.mime.startsWith("video/") && !staged.mime.startsWith("image/")) {
                throw IOException("Expected an image or video, received ${staged.mime}")
            }
            val record = pendingStages.record(staged, draftId)
            val finalRelative =
                record.suggestedFinalRelativePath.ifBlank {
                    error("Rust stage must return suggestedFinalRelativePath")
                }
            // Preview map keys the owner-resolved relative path — the exact
            // destination the draft body writes — and points at the staging
            // absolute path until promote commits final.
            val stagingFile = File(record.stagingPath)
            updateCommittedEntries(preview = MediaEntryId(finalRelative)) { current ->
                current + (
                    MediaEntryId(finalRelative) to
                        MediaImageDescriptor(
                            location = StorageLocation(fileLocationRaw(stagingFile)),
                            contentId = record.digest,
                        )
                    )
            }
            // Markdown destinations use the owner-resolved relative path (never hash basename).
            StorageLocation(finalRelative)
        } finally {
            if (cleanupTemp) {
                Files.deleteIfExists(File(stageSourcePath).toPath())
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeImageLocations(): Flow<ImageLocationSnapshot> =
        combine(mediaSelections, inventoryRefresh) { selection, _ -> selection }
            .flatMapLatest { request ->
                val selection = request.directories
                // One cancellable load owns one immutable selection. Receipt updates below are
                // pure merges; importing an image cannot trigger another whole-tree scan.
                combine(loadImageInventory(request), committedMedia, lookupFailure) { inventory, committed, failure ->
                    when (inventory) {
                        ImageLocationSnapshot.Loading -> inventory

                        is ImageLocationSnapshot.Unavailable -> inventory

                        is ImageLocationSnapshot.Ready -> {
                            val scoped = committed.entriesFor(
                                selection.workspaceLocation?.let(::StorageLocation),
                                request.generation,
                            )
                            // A current-generation native receipt is newer evidence than this
                            // directory observation; a newly committed file need not exist in it.
                            if (failure != null && failure.first == request) {
                                failure.second
                            } else {
                                inventory.copy(entries = scoped)
                            }
                        }
                    }
                }
            }.distinctUntilChanged()

    private fun loadImageInventory(request: MediaInventoryRequest): Flow<ImageLocationSnapshot> = flow {
        val selection = request.directories
        if (selection.imageLocation == null) {
            emit(ImageLocationSnapshot.Ready(emptyMap()))
            return@flow
        }
        emit(ImageLocationSnapshot.Loading)
        val exactLookup = if (selection.needsInventoryLoad()) {
            null
        } else {
            val aliasesRequested = CompletableDeferred<Unit>()
            val exact = safImageLocations(request, workspaceMount, committedLocation) { failure ->
                lookupFailure.value = request to imageInventoryUnavailable(selection, failure)
            }
            val exactBatch = committedLocationBatch?.let { batchResolver ->
                safImageLocationsBatch(request, workspaceMount, batchResolver) { failure ->
                    lookupFailure.value = request to imageInventoryUnavailable(selection, failure)
                }
            }
            emit(
                ImageLocationSnapshot.Ready(
                    emptyMap(),
                    ImageLocationIndex { path, basename ->
                        if (basename) {
                            if (isValidWorkspacePath(path) && workspaceMount.value.mediaInventoryRequest() == request) {
                                aliasesRequested.complete(Unit)
                            }
                            emptyMap()
                        } else {
                            exact(path)
                        }
                    },
                ),
            )
            aliasesRequested.await()
            exact to exactBatch
        }
        val result = try {
            val aliases = withContext(dispatcherProvider.io) { indexImages(selection) }
            val locations = if (exactLookup == null) {
                aliases
            } else {
                val (singleExact, batchExact) = exactLookup
                object : ImageLocationIndex {
                    override fun find(path: String, basename: Boolean): Map<MediaEntryId, MediaImageDescriptor> {
                        val query = ImageLocationQuery(path, basename)
                        return findBatch(listOf(query))[query].orEmpty()
                    }

                    override fun findBatch(
                        queries: List<ImageLocationQuery>,
                    ): Map<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>> {
                        if (workspaceMount.value.mediaInventoryRequest() != request) return emptyMap()
                        val indexed = aliases.findBatch(queries.filter(ImageLocationQuery::basename))
                        val exactMap = batchExact?.invoke(queries.map(ImageLocationQuery::path))
                        return queries.associateWith { query ->
                            val resolvedExact = exactMap?.get(query.path) ?: singleExact(query.path)
                            indexed[query].orEmpty() + resolvedExact
                        }
                    }
                }
            }
            ImageLocationSnapshot.Ready(emptyMap(), locations)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            imageInventoryUnavailable(selection, failure)
        }
        emit(result)
    }

    // A pending row can be read before its file exists. Replace any cached miss with the
    // provider's final location and retire the draft preview in the same emission.
    override fun publishCommittedMedia(plans: List<MediaPromotePlan>, committedImages: () -> List<String>) {
        if (plans.isEmpty()) return
        val staged = plans.associate { MediaEntryId(it.finalRelativePath) to it.staged.digest }
        val paths = if (workspaceMount.value.attachments.yearly) {
            committedImages().filter(::isValidWorkspacePath).distinct()
        } else {
            staged.keys.map(MediaEntryId::raw)
        }
        val resolved = if (committedLocationBatch != null) {
            committedLocationBatch.invoke(paths)
        } else {
            paths.associateWith(committedLocation)
        }
        updateCommittedEntries(promoted = staged.keys) { current ->
            val next = current.toMutableMap()
            next.keys.removeAll(staged.keys)
            for ((path, location) in resolved) {
                if (location == null) continue
                val id = MediaEntryId(path)
                // Rewritten names have no witnessed digest association in the host plan.
                // Never infer identity from a basename or the order of markdown attachments.
                val digest = staged[id] ?: current[id]?.takeIf { it.location == location }?.contentId
                next[id] = MediaImageDescriptor(location, digest)
            }
            next
        }
    }

    /** Invalidates location observations; the subscriber replaces the disk inventory in pages. */
    override suspend fun refreshImageLocations() {
        lookupFailure.value = null
        committedMedia.update { current ->
            current.copy(
                entries = current.entries.filterKeys { it in current.previews },
            )
        }
        inventoryRefresh.update { it + 1 }
    }

    override suspend fun allocateVoiceCaptureTarget(entryId: MediaEntryId): StorageLocation = mediaWrite {
        checkNotNull(workspaceMount.value.attachments.recordings) { "Select a recording directory" }
        val root = stageRoot.requireRoot()
        val extension =
            entryId.raw
                .substringAfterLast('.', missingDelimiterValue = "m4a")
                .ifBlank { "m4a" }
        val path = mediaPort.allocateRecordingTarget(mediaRoot = root, extension = extension)
        // Recording path is staged only — no sync journal until finalize+promote (caller).
        StorageLocation(fileLocationRaw(File(path)))
    }

    override suspend fun finalizeVoiceCapture(
        recordingLocation: StorageLocation,
        humanNameHint: String,
        draftId: DraftId,
    ): StorageLocation = mediaWrite {
        val mediaRoot = stageRoot.requireRoot()
        checkNotNull(workspaceMount.value.attachments.recordings) { "Select a recording directory" }
        val recordingPath = absoluteFilesystemPath(recordingLocation.raw)
        val staged =
            mediaPort.finalizeRecording(
                mediaRoot = mediaRoot,
                recordingPath = recordingPath,
                humanNameHint = humanNameHint.ifBlank { "voice.m4a" },
            )
        val record = pendingStages.record(staged, draftId)
        val finalRelative =
            record.suggestedFinalRelativePath.ifBlank {
                error("Rust finalizeRecording must return suggestedFinalRelativePath")
            }
        StorageLocation(finalRelative)
    }

    override suspend fun removeVoiceCapture(
        entryId: MediaEntryId,
        captureLocation: StorageLocation,
        draftId: DraftId,
    ) {
        mediaWrite {
            // D4/D6: removeVoiceCapture is draft/cancel only (unpromoted allocate or finalize stage).
            // Never journal sync delete here — uncommitted capture names must not look committed.
            pendingStages.releaseDraftDestination(draftId, entryId.raw)
            // Delete exactly the bound capture target. A fuzzy name match could destroy a sibling
            // recording, so only the target the session actually wrote is removed.
            val target = plainFilesystemPath(captureLocation.raw)
            if (target.isNotEmpty()) {
                File(target).delete()
            }
        }
    }

    /**
     * Session-owned two-phase orphan sweep at an operation boundary (delete / maintenance).
     *
     * The Rust session enumerates `media/` candidates, then inside its transaction lock recomputes
     * the complete protection set — live and trashed bodies, in-window history revisions, conflict
     * drafts, frozen transactions, and stage-ledger leases — before moving unreferenced objects to
     * media-trash and purging expired entries. Kotlin supplies exactly one fact kind the Rust
     * draft store cannot see: the DataStore editor-draft bodies, passed as sweep-scoped guards so
     * media referenced only by an unsaved draft is never reclaimed under it. Wrapping the call in
     * `mediaWrite` keeps the sweep inside the workspace mutation lease so a workspace transition
     * drains it like every other writer.
     */
    override suspend fun runOrphanSweepAtOperationBoundary() {
        mediaWrite {
            mediaPort.sessionMediaOrphanSweep(
                nowMs = clockMs(),
                recoveryWindowMs = recoveryWindowMs,
                externalDrafts = externalDraftGuards(),
            )
        }
    }

    /**
     * Snapshot of the durable Kotlin editor drafts as sweep guards. Each draft's durable id is
     * the diagnostic owner; the Rust side projects the body inside the sweep lock and persists
     * nothing. A corrupt draft read surfaces through the repository contract rather than
     * silently dropping protection.
     */
    private suspend fun externalDraftGuards(): List<MediaSweepDraftGuard> = listOfNotNull(
        createDraftRepository.read()?.let { draft ->
            MediaSweepDraftGuard(ownerId = draft.draftId.value, content = draft.content)
        },
        editDraftRepository.read()?.let { draft ->
            MediaSweepDraftGuard(ownerId = draft.draftId.value, content = draft.content)
        },
    )

    /**
     * Restart reconciliation: reads this draft's lease rows straight from the Rust stage ledger,
     * including rows whose staged bytes vanished. The ledger remains the only authority — this is
     * a read view, never a second bookkeeping source.
     */
    override suspend fun reconcileDraftMedia(draftId: DraftId): DraftMediaReconciliation =
        withContext(dispatcherProvider.io) {
            DraftMediaReconciliation(
                draftId = draftId,
                records =
                pendingStages.draftRecords(draftId).map { record ->
                    DraftStagedMediaRef(
                        artifactId = record.artifactId,
                        relativePath = record.suggestedFinalRelativePath,
                        stagedBytesPresent = record.stagedBytesPresent,
                    )
                },
            )
        }

    /**
     * Drops every lease the draft still owns. Bytes only die when no other holder leases them, so
     * media re-leased to a frozen pending operation survives this cleanup. Also evicts the staged
     * preview entries so a discarded draft's media cannot resolve through the location map.
     */
    override suspend fun releaseDraftLeases(draftId: DraftId) {
        val mount = workspaceMount.value
        if (!mount.admitsProjectionReads) {
            mediaWrite { releaseDraftFromStageLedger(draftId) }
            return
        }
        val existingRecords = withContext(dispatcherProvider.io) { pendingStages.draftRecords(draftId) }
        if (existingRecords.isEmpty()) return
        if (mount.freshness !is ProjectionFreshness.Verified) {
            withContext(dispatcherProvider.io) { releaseDraftFromStageLedger(draftId) }
        } else {
            mediaWrite { releaseDraftFromStageLedger(draftId) }
        }
    }

    private fun releaseDraftFromStageLedger(draftId: DraftId) {
        val released = pendingStages.releaseDraft(draftId)
        if (released.isNotEmpty()) {
            val releasedKeys = released.filterNot { record ->
                record.leases.any { it.ownerKind == MediaStageOwnerKind.Draft && it.ownerId != draftId.value }
            }.mapTo(mutableSetOf()) { MediaEntryId(it.suggestedFinalRelativePath) }
            committedMedia.update { current ->
                val removed = current.previews.intersect(releasedKeys)
                current.copy(entries = current.entries - removed, previews = current.previews - removed)
            }
        }
    }

    /**
     * Admits one media mutation through the workspace lease before any staging or promote runs.
     *
     * Registration (not a bare check) is what lets a workspace switch drain media writers instead
     * of racing them into a workspace that is already being retired.
     */
    private suspend fun <T> mediaWrite(block: suspend () -> T): T =
        writeLease.withWrite { withContext(dispatcherProvider.io) { block() } }

    /**
     * Never pass content:// to Rust. File paths may use DirectPath; URI/content sources are
     * bounded-copied into private temp and staged as StagedTemp (A4).
     *
     * Scheme detection is string-based so host JVM tests can exercise the edge without a full
     * Android Uri implementation for file paths.
     */
    private fun prepareStageSource(raw: String): StageSourcePrep {
        val trimmed = raw.trim()
        when {
            trimmed.startsWith("content:", ignoreCase = true) -> {
                val name = trimmed.substringAfterLast('/').substringBefore('?').ifBlank { "import" }
                val hint = if ('.' in name) {
                    name
                } else {
                    when (context.contentResolver.getType(trimmed.toUri())) {
                        "video/mp4", "video/x-m4v" -> "$name.mp4"
                        "video/quicktime" -> "$name.mov"
                        else -> name
                    }
                }
                val temp =
                    copyStreamToPrivateTemp(
                        openSourceStream(trimmed),
                        prefix = "lomo-stage-img-",
                        nameHint = hint,
                        diagnostic = trimmed,
                    )
                return StageSourcePrep(
                    path = temp.absolutePath,
                    kind = MediaSourceKind.StagedTemp,
                    humanHint = hint,
                    cleanupTemp = true,
                )
            }

            trimmed.startsWith("file:", ignoreCase = true) -> {
                val file = File(plainFilesystemPath(trimmed))
                if (file.isFile) {
                    return StageSourcePrep(
                        path = file.absolutePath,
                        kind = MediaSourceKind.DirectPath,
                        humanHint = file.name,
                        cleanupTemp = false,
                    )
                }
            }

            else -> {
                val asFile = File(trimmed)
                if (asFile.isFile) {
                    return StageSourcePrep(
                        path = asFile.absolutePath,
                        kind = MediaSourceKind.DirectPath,
                        humanHint = asFile.name,
                        cleanupTemp = false,
                    )
                }
            }
        }
        // Fallback: try content resolver with Android Uri (production content providers).
        val uri = trimmed.toUri()
        val hint = uri.lastPathSegment?.substringAfterLast('/') ?: "import.bin"
        val temp =
            copyStreamToPrivateTemp(
                openSourceStream(trimmed),
                prefix = "lomo-stage-img-",
                nameHint = hint,
                diagnostic = trimmed,
            )
        return StageSourcePrep(
            path = temp.absolutePath,
            kind = MediaSourceKind.StagedTemp,
            humanHint = hint,
            cleanupTemp = true,
        )
    }

    private fun openSourceStream(raw: String): InputStream {
        if (raw.startsWith("content:", ignoreCase = true) ||
            raw.startsWith("http:", ignoreCase = true) ||
            raw.startsWith("https:", ignoreCase = true)
        ) {
            return context.contentResolver.openInputStream(raw.toUri())
                ?: throw IOException("Unable to open media source: $raw")
        }
        val file = File(plainFilesystemPath(raw))
        if (file.isFile) {
            return file.inputStream()
        }
        return context.contentResolver.openInputStream(raw.toUri())
            ?: throw IOException("Unable to open media source: $raw")
    }

    private fun copyStreamToPrivateTemp(
        input: InputStream,
        prefix: String,
        nameHint: String,
        diagnostic: String,
    ): File {
        val ext =
            nameHint
                .substringAfterLast('.', missingDelimiterValue = "")
                .takeIf { it.length in 1..8 && it.all { ch -> ch.isLetterOrDigit() } }
                ?.let { ".$it" }
                ?: ".bin"
        var temp: File? = null
        var copied = false
        try {
            val file = input.use { stream ->
                // behavior-contract: blocking-io-ok: media staging is invoked from Dispatchers.IO workers
                val target = File.createTempFile(prefix, ext, context.cacheDir)
                temp = target
                target.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var total = 0L
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) throw IOException("Media stage source returned no bytes before EOF")
                        total += read
                        if (total > maxStageBytes) {
                            throw IOException(
                                "Media stage source exceeds maxStageBytes=$maxStageBytes ($diagnostic)",
                            )
                        }
                        output.write(buffer, 0, read)
                    }
                }
                target
            }
            copied = true
            return file
        } finally {
            if (!copied) temp?.let { Files.deleteIfExists(it.toPath()) }
        }
    }

    private fun fileLocationRaw(file: File): String = file.toPath().toUri().toASCIIString()

    /** Decode file:// or plain absolute path without requiring the file to exist yet. */
    private fun plainFilesystemPath(raw: String): String {
        val trimmed = raw.trim()
        require(!trimmed.startsWith("content:", ignoreCase = true)) {
            "voice capture path must not be a content:// path"
        }
        return if (trimmed.startsWith("file:", ignoreCase = true)) File(URI(trimmed)).path else trimmed
    }

    /** Resolves the recording's actual file before it reaches the path-only Rust boundary. */
    private fun absoluteFilesystemPath(raw: String): String = plainFilesystemPath(raw).also { path ->
        require(path.isNotBlank()) { "voice recording path must not be blank" }
        require(File(path).isFile) { "voice recording path is not a file: $path" }
    }

    private data class StageSourcePrep(
        val path: String,
        val kind: MediaSourceKind,
        val humanHint: String,
        val cleanupTemp: Boolean,
    )

    companion object {
        private const val COPY_BUFFER_BYTES = 64 * 1024
        private const val MAX_RECENT_IMAGE_RECEIPTS = 2_048

        /** Matches Rust media DEFAULT_RECOVERY_WINDOW_MS (30 days). */
        const val DEFAULT_RECOVERY_WINDOW_MS: Long = 30L * 24L * 60L * 60L * 1000L

        /** Bounded SAF/content stage copy (A4). 512 MiB hard ceiling at host edge. */
        const val DEFAULT_MAX_STAGE_BYTES: Long = 512L * 1024L * 1024L
    }
}

/**
 * Short-lived commit receipts and active draft previews scoped to their producing workspace.
 */
private data class CommittedMediaLocations(
    val workspace: StorageLocation?,
    val generation: MediaInventoryGeneration?,
    val entries: Map<MediaEntryId, MediaImageDescriptor>,
    val previews: Set<MediaEntryId> = emptySet(),
) {
    fun entriesFor(
        installed: StorageLocation?,
        installedGeneration: MediaInventoryGeneration?,
    ): Map<MediaEntryId, MediaImageDescriptor> = when {
        workspace != installed -> emptyMap()
        generation == installedGeneration -> entries
        else -> entries.filterKeys { it in previews }
    }

    fun previewsFor(installed: StorageLocation?): Set<MediaEntryId> =
        if (workspace == installed) previews else emptySet()
}

private fun MediaStorageSelection.needsInventoryLoad(): Boolean {
    if (!yearly) return true
    val workspace = workspaceLocation?.trim().orEmpty()
    return workspace.isNotEmpty() && !workspace.startsWith("content:", ignoreCase = true)
}

/** Cache provenance is the installed native generation; ordinary projection revisions do not change bindings. */
private data class MediaInventoryGeneration(val workspaceId: String, val generation: Long, val yearly: Boolean)

private data class MediaInventoryRequest(
    val directories: MediaStorageSelection,
    val generation: MediaInventoryGeneration?,
)

private fun WorkspaceMount.mediaGeneration(): MediaInventoryGeneration? =
    authority?.let { MediaInventoryGeneration(it.workspaceId, it.generation, attachments.yearly) }

private fun WorkspaceMount.mediaInventoryRequest(): MediaInventoryRequest = MediaInventoryRequest(
    directories = MediaStorageSelection(location?.raw, attachments.images?.raw, attachments.yearly),
    generation = mediaGeneration(),
)

private fun safImageLocationsBatch(
    request: MediaInventoryRequest,
    mount: StateFlow<WorkspaceMount>,
    resolveBatch: (Collection<String>) -> Map<String, StorageLocation?>,
    onFailure: (Throwable) -> Unit,
): (Collection<String>) -> Map<String, Map<MediaEntryId, MediaImageDescriptor>> = lookup@{ paths ->
    if (mount.value.mediaInventoryRequest() != request) return@lookup emptyMap()
    val valid = paths.filter(::isValidWorkspacePath)
    if (valid.isEmpty()) return@lookup emptyMap()
    val observed = try {
        Result.success(resolveBatch(valid))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
    observed.fold(
        onSuccess = { resolved ->
            if (mount.value.mediaInventoryRequest() != request) {
                emptyMap()
            } else {
                resolved.mapValues { (path, location) ->
                    if (location == null) {
                        emptyMap()
                    } else {
                        mapOf(MediaEntryId(path) to MediaImageDescriptor(location, contentId = null))
                    }
                }
            }
        },
        onFailure = {
            onFailure(it)
            emptyMap()
        },
    )
}

private fun safImageLocations(
    request: MediaInventoryRequest,
    mount: StateFlow<WorkspaceMount>,
    resolve: (String) -> StorageLocation?,
    onFailure: (Throwable) -> Unit,
): (String) -> Map<MediaEntryId, MediaImageDescriptor> = lookup@{ path ->
    if (!isValidWorkspacePath(path) || mount.value.mediaInventoryRequest() != request) return@lookup emptyMap()
    val observed = try {
        Result.success(resolve(path))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
    observed.fold(
        onSuccess = { location ->
            if (location == null || mount.value.mediaInventoryRequest() != request) {
                emptyMap()
            } else {
                mapOf(MediaEntryId(path) to MediaImageDescriptor(location, contentId = null))
            }
        },
        onFailure = {
            onFailure(it)
            emptyMap()
        },
    )
}

private fun imageInventoryUnavailable(
    selection: MediaStorageSelection,
    failure: Throwable,
): ImageLocationSnapshot.Unavailable {
    Timber.w(failure, "Image inventory unavailable for %s", selection)
    return ImageLocationSnapshot.Unavailable(
        code = when (failure) {
            is PlatformActionAccessException -> failure.code
            is SecurityException -> "saf_grant_revoked"
            else -> "image_inventory_unavailable"
        },
        diagnostic = failure.message ?: failure.javaClass.simpleName,
    )
}
