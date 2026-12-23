package com.lomo.app.testing.fakes

import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.MediaRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

class FakeMediaRepository : MediaRepository {
    private val _imageLocations = MutableStateFlow<Map<MediaEntryId, MediaImageDescriptor>>(emptyMap())

    fun setImageLocations(locations: Map<MediaEntryId, StorageLocation>) {
        _imageLocations.value =
            locations.mapValues { (_, location) ->
                MediaImageDescriptor(location = location, contentId = null)
            }
    }

    fun setImageDescriptors(descriptors: Map<MediaEntryId, MediaImageDescriptor>) {
        _imageLocations.value = descriptors
    }

    override suspend fun importImage(
        source: StorageLocation,
        draftId: com.lomo.domain.model.DraftId,
    ): StorageLocation = source

    override fun observeImageLocations(): Flow<ImageLocationSnapshot> =
        _imageLocations.map { ImageLocationSnapshot.Ready(it) }

    var inventoryScans = 0
        private set

    override suspend fun refreshImageLocations() {
        inventoryScans++
    }

    override suspend fun allocateVoiceCaptureTarget(entryId: MediaEntryId): StorageLocation = StorageLocation("")

    override suspend fun finalizeVoiceCapture(
        recordingLocation: StorageLocation,
        humanNameHint: String,
        draftId: com.lomo.domain.model.DraftId,
    ): StorageLocation = StorageLocation(humanNameHint.ifBlank { "voice.m4a" })

    override suspend fun removeVoiceCapture(
        entryId: MediaEntryId,
        captureLocation: StorageLocation,
        draftId: com.lomo.domain.model.DraftId,
    ) {}

    override suspend fun runOrphanSweepAtOperationBoundary() {}

    var reconcileResult: com.lomo.domain.model.DraftMediaReconciliation? = null

    override suspend fun reconcileDraftMedia(
        draftId: com.lomo.domain.model.DraftId,
    ): com.lomo.domain.model.DraftMediaReconciliation = reconcileResult
        ?: com.lomo.domain.model.DraftMediaReconciliation(draftId = draftId, records = emptyList())

    override suspend fun releaseDraftLeases(draftId: com.lomo.domain.model.DraftId) {
        reconcileResult = reconcileResult?.takeUnless { it.draftId == draftId }
    }
}
