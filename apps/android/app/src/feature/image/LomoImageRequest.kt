package com.lomo.app.feature.image

import android.content.Context
import coil3.request.ImageRequest
import coil3.size.Scale
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.ui.component.image.imagePreviewTier

/** Lets Coil key the decoded image using the request's own size and scale. */
internal fun lomoSizedImageRequest(
    context: Context,
    url: String,
    configure: ImageRequest.Builder.() -> Unit = {},
): ImageRequest = ImageRequest
    .Builder(context)
    .data(url)
    .apply(configure)
    .build()

/** The blurred background reuses the grid derivative and its decoded size. */
internal fun galleryBackgroundImageRequest(context: Context, url: String): ImageRequest = ImageRequest
    .Builder(context)
    .data(url)
    .imagePreviewTier(ImagePreviewTier.Grid)
    .size(ImagePreviewTier.Grid.longestEdgePx)
    .scale(Scale.FIT)
    .build()
