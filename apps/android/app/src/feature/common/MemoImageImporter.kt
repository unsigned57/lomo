package com.lomo.app.feature.common

import android.net.Uri
import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.MediaRepository

class MemoImageImporter(private val media: MediaRepository) {
    /** Publish the completed prefix once, even if the next selection fails. */
    suspend fun importImages(
        uris: List<Uri>,
        draftId: DraftId,
        onResult: (List<String>) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        val saved = mutableListOf<String>()
        val result = runSuspendCatching {
            for (uri in uris) {
                val path = media.importImage(StorageLocation(uri.toString()), draftId).raw
                saved += path
            }
        }
        if (saved.isNotEmpty()) onResult(saved)
        result.onFailure(onFailure)
    }
}
