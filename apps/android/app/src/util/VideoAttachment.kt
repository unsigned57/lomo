package com.lomo.app.util

import java.util.Locale

/** Gallery projections carry destinations without the render document's media class. */
internal fun String.videoExtension(): String? {
    val extension = substringBefore('#').substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT)
    return when (extension) {
        "mp4", "mov", "m4v", "webm", "mkv", "3gp" -> extension
        else -> null
    }
}

internal fun String.isVideoAttachment(): Boolean = videoExtension() != null
