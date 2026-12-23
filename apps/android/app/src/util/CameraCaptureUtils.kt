package com.lomo.app.util

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.lomo.domain.model.DraftId
import timber.log.Timber
import java.io.File
import java.io.Serializable

internal enum class CameraMode(val suffix: String) {
    PHOTO(".jpg"),
    VIDEO(".mp4"),
}

internal data class PendingCapture(val file: File, val owner: String) : Serializable {
    fun uri(context: Context): Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    fun belongsTo(draft: DraftId): Boolean = owner == draft.value

    fun accept(success: Boolean, draft: DraftId): Boolean {
        if (success && belongsTo(draft) && file.length() > 0L) return true
        discard()
        return false
    }

    fun discard() {
        if (!file.delete() && file.exists()) Timber.w("Unable to remove temporary camera capture")
    }

    companion object {
        // Preserve the identity of captures saved by the original Serializable class.
        private const val serialVersionUID = -71053682882993815L

        fun create(cacheDir: File, mode: CameraMode, draft: DraftId): PendingCapture {
            val directory = File(cacheDir, "shared_memos").apply { mkdirs() }
            // behavior-contract: blocking-io-ok: the camera requires an existing output before launch
            val file = File.createTempFile("camera_capture_", mode.suffix, directory)
            return PendingCapture(file, draft.value)
        }
    }
}
