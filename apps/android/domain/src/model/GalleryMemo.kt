package com.lomo.domain.model

data class GalleryMemo(
    val id: String,
    val timestamp: Long,
    val updatedAt: Long = timestamp,
    val dateKey: String,
    val timePart: String = "",
    val imageUrls: List<String>,
    val isPinned: Boolean = false,
    val contentRevision: Long? = null,
    val fileFingerprint: String? = null,
    val layoutBandId: String = id,
    val primaryImageGeometry: GalleryImageGeometry? = null,
) {
    fun displayTimestamp(): String = if (timePart.isNotBlank()) "$dateKey $timePart" else dateKey
}

data class GalleryImageGeometry(
    val sourceKey: String,
    val width: Int,
    val height: Int,
    val placeholderArgb: Int?,
    val thumbHash: ByteArray = ByteArray(0),
) {
    val aspectRatio: Float get() = width.toFloat() / height

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GalleryImageGeometry) return false
        return sourceKey == other.sourceKey &&
            width == other.width &&
            height == other.height &&
            placeholderArgb == other.placeholderArgb &&
            thumbHash.contentEquals(other.thumbHash)
    }

    override fun hashCode(): Int {
        var result = sourceKey.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + (placeholderArgb ?: 0)
        result = 31 * result + thumbHash.contentHashCode()
        return result
    }
}
