package com.lomo.app.navigation

import com.lomo.app.feature.gallery.GallerySelection
import com.lomo.app.feature.image.ImageViewerRequest
import com.lomo.ui.util.SynchronizedLruStore
import java.net.URLEncoder
import java.util.UUID

internal const val ROUTE_CAPACITY = 64
internal const val ROUTE_TTL_MILLIS = 10 * 60 * 1000L

/** This key identifies a single navigation handoff, independent of the note identity. */
internal fun newRouteKey(): String = UUID.randomUUID().toString()

/** One bounded cache per kind of payload, owned by the application graph. */
internal class NavigationPayloadRegistry<T : Any>(private val clock: () -> Long) {
    private data class Entry<T : Any>(val payload: T, val created: Long)

    private val entries = SynchronizedLruStore<String, Entry<T>>(ROUTE_CAPACITY)

    @Synchronized
    fun put(payload: T): String {
        val now = clock()
        entries.snapshot().forEach { (key, entry) ->
            if (now - entry.created > ROUTE_TTL_MILLIS) entries.remove(key)
        }
        val key = newRouteKey()
        entries.put(key, Entry(payload, now))
        return key
    }

    @Synchronized
    fun get(key: String): T? = entries.get(key)?.let { entry ->
        if (clock() - entry.created <= ROUTE_TTL_MILLIS) {
            entry.payload
        } else {
            entries.remove(key)
            null
        }
    }

    @Synchronized
    fun remove(key: String): T? = entries.remove(key)?.takeIf { clock() - it.created <= ROUTE_TTL_MILLIS }?.payload
}

/** A single image retains the displayed note. A paged gallery needs only the selected identity. */
internal class ViewerRoutes(clock: () -> Long = System::currentTimeMillis) {
    private val images = NavigationPayloadRegistry<ImageViewerRequest>(clock)
    private val gallery = NavigationPayloadRegistry<String>(clock)

    fun openImage(request: ImageViewerRequest): NavRoute.ImageViewer = NavRoute.ImageViewer(
        url = URLEncoder.encode(request.imageUrls[request.initialIndex], Charsets.UTF_8.name()),
        payloadKey = images.put(request),
        initialIndex = request.initialIndex,
        memoId = request.memoId,
    )

    fun image(route: NavRoute.ImageViewer): ImageViewerRequest? = images.get(route.payloadKey)

    fun openGallery(selection: GallerySelection): NavRoute.GalleryReel = NavRoute.GalleryReel(
        payloadKey = gallery.put(selection.memoId),
        initialMemoIndex = selection.memoIndex,
        initialImageIndex = selection.imageIndex,
    )

    fun selection(route: NavRoute.GalleryReel): GallerySelection? = gallery.get(route.payloadKey)?.let { id ->
        GallerySelection(id, route.initialMemoIndex, route.initialImageIndex)
    }
}
