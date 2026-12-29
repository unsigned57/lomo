package com.lomo.app.feature.gallery

import kotlinx.collections.immutable.ImmutableList

private const val GALLERY_DEFAULT_ASPECT_RATIO = 1f
internal const val GALLERY_MOSAIC_COLUMN_COUNT = 12

internal data class GalleryLayoutInput(val memoId: String, val firstImageUrl: String, val aspectRatio: Float)

data class GalleryMosaicTile(
    val memoId: String,
    val firstImageUrl: String,
    val column: Int,
    val row: Int,
    val columnSpan: Int,
    val rowSpan: Int,
)

data class GalleryMosaicLayout(val tiles: ImmutableList<GalleryMosaicTile>, val rowCount: Int) {
    val key: String = tiles.joinToString(separator = "|") { it.memoId }
}

fun gallerySharedElementKey(memoId: String, imageIndex: Int): String = "gallery:$memoId:$imageIndex"

/** The cursor returns contiguous bands. Only a changed band allocates planning inputs. */
internal class IncrementalGalleryMosaicPlanner {
    private class Band(val inputs: List<GalleryLayoutInput>) {
        val layouts = planGalleryMosaicLayout(inputs)

        fun matches(items: List<GalleryUiItem>, start: Int, end: Int, aspects: Map<String, Float>): Boolean {
            var index = 0
            for (position in start until end) {
                val item = items[position]
                val url = item.imageUrls.firstOrNull() ?: continue
                val input = inputs.getOrNull(index++) ?: return false
                if (input.memoId != item.memoId || input.firstImageUrl != url ||
                    input.aspectRatio != sanitizeGalleryAspect(aspects[item.memoId])
                ) {
                    return false
                }
            }
            return index == inputs.size
        }
    }

    private var cache: Map<String, Band> = emptyMap()

    fun plan(items: List<GalleryUiItem>, aspects: Map<String, Float>): List<GalleryMosaicLayout> {
        val next = HashMap<String, Band>(cache.size)
        val result = ArrayList<GalleryMosaicLayout>(cache.size)
        var start = 0
        while (start < items.size) {
            val bandId = items[start].layoutBandId
            var end = start + 1
            while (end < items.size && items[end].layoutBandId == bandId) end++
            val cached = cache[bandId]
            val band = if (cached != null && cached.matches(items, start, end, aspects)) {
                cached
            } else {
                val inputs = ArrayList<GalleryLayoutInput>(end - start)
                for (position in start until end) {
                    val item = items[position]
                    val url = item.imageUrls.firstOrNull() ?: continue
                    inputs += GalleryLayoutInput(item.memoId, url, sanitizeGalleryAspect(aspects[item.memoId]))
                }
                Band(inputs)
            }
            next[bandId] = band
            result.addAll(band.layouts)
            start = end
        }
        cache = next
        return result
    }
}

internal fun sanitizeGalleryAspect(aspectRatio: Float?): Float = aspectRatio
    ?.takeIf { it.isFinite() && it > 0f }
    ?: GALLERY_DEFAULT_ASPECT_RATIO
