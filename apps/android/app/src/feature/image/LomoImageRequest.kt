package com.lomo.app.feature.image

import android.content.Context
import coil3.request.ImageRequest
import coil3.size.Scale

/**
 * Builds a Coil [ImageRequest] that uses the url itself as both the memory
 * cache key and the placeholder memory cache key, so that all consumers of a
 * given url (gallery grid, gallery reel blur background, preloader, etc.)
 * share the same cache slot regardless of the decoded display size Coil would
 * otherwise derive from layout.
 */
internal fun lomoSharedKeyImageRequest(
    context: Context,
    url: String,
    configure: ImageRequest.Builder.() -> Unit = {},
): ImageRequest = ImageRequest
    .Builder(context)
    .data(url)
    .memoryCacheKey(url)
    .placeholderMemoryCacheKey(url)
    .apply(configure)
    .build()

private const val GALLERY_BACKGROUND_SIZE = 512

/** The blurred preview shares source bytes with the photo and caches its own decoded size. */
internal fun galleryBackgroundImageRequest(context: Context, url: String): ImageRequest = ImageRequest
    .Builder(context)
    .data(url)
    .memoryCacheKey("$url|gallery-background")
    .placeholderMemoryCacheKey(url)
    .size(GALLERY_BACKGROUND_SIZE)
    .scale(Scale.FIT)
    .build()
