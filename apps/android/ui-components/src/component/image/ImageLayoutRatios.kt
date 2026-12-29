package com.lomo.ui.component.image

import com.lomo.ui.util.SynchronizedLruStore

/** Layout hints shared by viewport preloading, Markdown and the gallery. Never holds a bitmap. */
object ImageLayoutRatios {
    private const val MAX_ENTRIES = 256
    private val cache = SynchronizedLruStore<String, Float>(MAX_ENTRIES)

    fun get(source: String): Float? = cache.get(source)

    fun record(source: String, ratio: Float) {
        if (ratio.isFinite() && ratio > 0f) cache.put(source, ratio)
    }

    internal fun clear() = cache.clear()
}
