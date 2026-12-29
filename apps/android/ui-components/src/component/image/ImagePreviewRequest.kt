package com.lomo.ui.component.image

import coil3.Extras
import coil3.request.ImageRequest
import coil3.request.Options
import com.lomo.domain.model.ImagePreviewTier

private val imagePreviewTierKey = Extras.Key<ImagePreviewTier?>(null)

fun ImageRequest.Builder.imagePreviewTier(tier: ImagePreviewTier): ImageRequest.Builder = apply {
    extras[imagePreviewTierKey] = tier
}

val ImageRequest.imagePreviewTier: ImagePreviewTier?
    get() = extras[imagePreviewTierKey]

val Options.imagePreviewTier: ImagePreviewTier?
    get() = extras[imagePreviewTierKey]
