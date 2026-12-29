package com.lomo.data.repository

import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.MediaRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

internal class RecordingMediaRepository : MediaRepository {
    private val locations = MutableStateFlow<Map<MediaEntryId, MediaImageDescriptor>>(emptyMap())

    var refreshImageLocationsCallCount: Int = 0
        private set

    var finalizeCallCount: Int = 0
        private set

    var orphanSweepCallCount: Int = 0
        private set

    /** When set, the next sweep throws it — lets callers prove post-commit isolation. */
    var orphanSweepFailure: Exception? = null

    override suspend fun importImage(
        source: StorageLocation,
        draftId: com.lomo.domain.model.DraftId,
    ): StorageLocation = source

    override fun observeImageLocations(): Flow<ImageLocationSnapshot> =
        locations.map { ImageLocationSnapshot.Ready(it) }

    override suspend fun refreshImageLocations() {
        refreshImageLocationsCallCount += 1
    }

    override suspend fun allocateVoiceCaptureTarget(entryId: MediaEntryId): StorageLocation =
        StorageLocation("file:///tmp/stage/${entryId.raw}")

    override suspend fun finalizeVoiceCapture(
        recordingLocation: StorageLocation,
        humanNameHint: String,
        draftId: com.lomo.domain.model.DraftId,
    ): StorageLocation {
        finalizeCallCount += 1
        val name = humanNameHint.ifBlank { "voice.m4a" }
        return StorageLocation("media/$name")
    }

    override suspend fun removeVoiceCapture(
        entryId: MediaEntryId,
        captureLocation: StorageLocation,
        draftId: com.lomo.domain.model.DraftId,
    ) = Unit

    override suspend fun runOrphanSweepAtOperationBoundary() {
        orphanSweepCallCount += 1
        orphanSweepFailure?.let { throw it }
    }

    override suspend fun reconcileDraftMedia(
        draftId: com.lomo.domain.model.DraftId,
    ): com.lomo.domain.model.DraftMediaReconciliation =
        com.lomo.domain.model.DraftMediaReconciliation(draftId = draftId, records = emptyList())

    val releasedDraftIds = mutableListOf<com.lomo.domain.model.DraftId>()

    override suspend fun releaseDraftLeases(draftId: com.lomo.domain.model.DraftId) {
        releasedDraftIds += draftId
    }
}

/**
 * MediaPort with no staged artifacts. Stage-lease queries return nothing and releases are no-ops,
 * which is the correct empty-ledger state for memo lifecycle tests that never import media.
 */
internal class NoOpMediaPort : com.lomo.data.engine.media.MediaPort {
    override fun stageMedia(
        mediaRoot: String,
        sourceKind: com.lomo.data.engine.media.MediaSourceKind,
        sourcePath: String,
        humanNameHint: String,
    ): com.lomo.data.engine.media.MediaStagedFacts = error("stageMedia is not expected")

    override fun recordStageLease(
        staged: com.lomo.data.engine.media.MediaStagedFacts,
        ownerKind: com.lomo.data.engine.media.MediaStageOwnerKind,
        ownerId: String,
    ): com.lomo.data.engine.media.MediaStageRecord = error("recordStageLease is not expected")

    override fun stageRecordsForOwner(
        mediaRoot: String,
        ownerKind: com.lomo.data.engine.media.MediaStageOwnerKind,
        ownerId: String,
    ): List<com.lomo.data.engine.media.MediaStageRecord> = emptyList()

    override fun transferStageLease(
        mediaRoot: String,
        from: com.lomo.data.engine.media.MediaStageLease,
        to: com.lomo.data.engine.media.MediaStageLease,
    ): com.lomo.data.engine.media.MediaStageRelease = error("transferStageLease is not expected")

    override fun releaseStageLease(
        mediaRoot: String,
        lease: com.lomo.data.engine.media.MediaStageLease,
    ): com.lomo.data.engine.media.MediaStageRelease = error("releaseStageLease is not expected")

    override fun allocateRecordingTarget(mediaRoot: String, extension: String): String =
        error("allocateRecordingTarget is not expected")

    override fun finalizeRecording(
        mediaRoot: String,
        recordingPath: String,
        humanNameHint: String,
    ): com.lomo.data.engine.media.MediaStagedFacts = error("finalizeRecording is not expected")

    override fun sessionMediaOrphanSweep(
        nowMs: Long?,
        recoveryWindowMs: Long,
        externalDrafts: List<com.lomo.data.engine.media.MediaSweepDraftGuard>,
    ): com.lomo.data.engine.media.MediaSweepReport = error("sessionMediaOrphanSweep is not expected")
}
