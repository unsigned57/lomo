package com.lomo.app.feature.gallery

import com.lomo.app.feature.image.loadDisplayPreview
import com.lomo.domain.model.GalleryImageGeometry
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.domain.repository.ImagePreviewRepository

/** Supplies the primary image geometry while a bounded gallery page is being presented. */
class GalleryImageProjection(private val previews: ImagePreviewRepository) {
    suspend fun resolve(source: String?, projected: GalleryImageGeometry?): GalleryImageGeometry? {
        if (source == null) return null
        if (projected?.sourceKey == source) return projected
        val preview = previews.loadDisplayPreview(source, ImagePreviewTier.Grid) ?: return null
        return GalleryImageGeometry(
            sourceKey = source,
            width = preview.width,
            height = preview.height,
            placeholderArgb = null,
            thumbHash = preview.thumbHash,
        )
    }
}
