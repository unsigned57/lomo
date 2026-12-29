package com.lomo.app.feature.gallery

import kotlinx.collections.immutable.toPersistentList
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val TRIPTYCH = 3
private const val QUARTET = 4
private const val FULL_BAND = 8
private const val MIN_SINGLE_HEIGHT = 6
private const val MAX_SINGLE_HEIGHT = 14

/** Slots are in reading order. Each composition fills the full twelve-column width. */
private data class Slot(val x: Int, val y: Int, val width: Int, val height: Int) {
    fun cropLoss(source: Float): Float {
        val aspect = width.toFloat() / height
        return 1f - min(source, aspect) / max(source, aspect)
    }
}

private val pairs = listOf(
    listOf(Slot(0, 0, 7, 6), Slot(7, 0, 5, 6)),
    listOf(Slot(0, 0, 5, 6), Slot(5, 0, 7, 6)),
    listOf(Slot(0, 0, 8, 5), Slot(8, 0, 4, 5)),
    listOf(Slot(0, 0, 4, 5), Slot(4, 0, 8, 5)),
    listOf(Slot(0, 0, 6, 9), Slot(6, 0, 6, 9)),
    listOf(Slot(0, 0, 6, 4), Slot(6, 0, 6, 4)),
)

private val triptychs = listOf(
    listOf(Slot(0, 0, 8, 8), Slot(8, 0, 4, 4), Slot(8, 4, 4, 4)),
    listOf(Slot(0, 0, 4, 4), Slot(4, 0, 8, 8), Slot(0, 4, 4, 4)),
    listOf(Slot(0, 0, 6, 10), Slot(6, 0, 6, 4), Slot(6, 4, 6, 6)),
    listOf(Slot(0, 0, 6, 6), Slot(6, 0, 6, 10), Slot(0, 6, 6, 4)),
    listOf(Slot(0, 0, 12, 5), Slot(0, 5, 5, 5), Slot(5, 5, 7, 5)),
    listOf(Slot(0, 0, 7, 5), Slot(7, 0, 5, 5), Slot(0, 5, 12, 5)),
    listOf(Slot(0, 0, 7, 6), Slot(7, 0, 5, 3), Slot(7, 3, 5, 3)),
    listOf(Slot(0, 0, 5, 3), Slot(5, 0, 7, 6), Slot(0, 3, 5, 3)),
)

private val quartets = listOf(
    listOf(Slot(0, 0, 5, 11), Slot(5, 0, 7, 7), Slot(5, 7, 4, 4), Slot(9, 7, 3, 4)),
    listOf(Slot(0, 0, 7, 7), Slot(7, 0, 5, 11), Slot(0, 7, 3, 4), Slot(3, 7, 4, 4)),
    listOf(Slot(0, 0, 7, 7), Slot(7, 0, 5, 5), Slot(7, 5, 5, 7), Slot(0, 7, 7, 5)),
    listOf(Slot(0, 0, 5, 5), Slot(5, 0, 7, 7), Slot(0, 5, 5, 7), Slot(5, 7, 7, 5)),
    listOf(Slot(0, 0, 8, 4), Slot(8, 0, 4, 4), Slot(0, 4, 5, 4), Slot(5, 4, 7, 4)),
    listOf(Slot(0, 0, 5, 4), Slot(5, 0, 7, 4), Slot(0, 4, 8, 4), Slot(8, 4, 4, 4)),
)

/** Keep group boundaries stable when a thumbnail supplies its aspect ratio after the first draw. */
internal fun planGalleryMosaicLayout(memos: List<GalleryLayoutInput>): List<GalleryMosaicLayout> = buildList {
    if (memos.isEmpty()) return@buildList
    var start = 0
    var mirror = (memos.first().memoId.hashCode() and 1) == 1
    while (start < memos.size) {
        val remaining = memos.size - start
        val count = when {
            remaining <= QUARTET -> remaining
            remaining == FULL_BAND - TRIPTYCH && start > 0 -> 2
            else -> TRIPTYCH
        }
        val group = memos.subList(start, start + count)
        val slots = slotsFor(group, mirror)
        val tiles = group.mapIndexed { index, memo ->
            val slot = slots[index]
            GalleryMosaicTile(memo.memoId, memo.firstImageUrl, slot.x, slot.y, slot.width, slot.height)
        }
        add(GalleryMosaicLayout(tiles.toPersistentList(), slots.maxOf { it.y + it.height }))
        if (count != 2) mirror = !mirror
        start += count
    }
}

private fun slotsFor(group: List<GalleryLayoutInput>, mirror: Boolean): List<Slot> {
    val candidates = when (group.size) {
        1 -> {
            val height = (GALLERY_MOSAIC_COLUMN_COUNT / group.single().aspectRatio)
                .roundToInt().coerceIn(MIN_SINGLE_HEIGHT, MAX_SINGLE_HEIGHT)
            return listOf(Slot(0, 0, GALLERY_MOSAIC_COLUMN_COUNT, height))
        }

        2 -> pairs

        TRIPTYCH -> triptychs

        QUARTET -> quartets

        else -> error("Invalid gallery group size: ${group.size}")
    }
    // Break ties consistently for each group, including after scrolling away and back.
    val ordered = if (mirror) candidates.asReversed() else candidates
    return ordered.minBy { slots ->
        var loss = 0f
        for (i in group.indices) loss += slots[i].cropLoss(group[i].aspectRatio)
        loss
    }
}
