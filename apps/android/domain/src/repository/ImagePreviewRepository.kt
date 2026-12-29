package com.lomo.domain.repository

import com.lomo.domain.model.ImagePreview
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.domain.model.StorageLocation

fun interface ImagePreviewRepository {
    /** Resolves a private encoded derivative for a local original. Remote images use their own loader. */
    suspend fun load(location: StorageLocation, tier: ImagePreviewTier): ImagePreview?
}
