package com.lomo.app.feature.gallery

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

@Immutable
data class GalleryReelEntry(val memoId: String, val imageUrls: ImmutableList<String>)

data class GalleryReelRequest(
    val entries: ImmutableList<GalleryReelEntry>,
    val initialMemoIndex: Int,
    val initialImageIndex: Int,
)

/** A cached position is a hint. Live pages can have a different order or fewer images. */
data class GallerySelection(val memoId: String, val memoIndex: Int, val imageIndex: Int) {
    fun request(items: List<GalleryUiItem>): GalleryReelRequest? {
        if (items.isEmpty()) return null
        val entries = items.filter { it.imageUrls.isNotEmpty() }
            .map { GalleryReelEntry(it.memoId, it.imageUrls) }
            .toImmutableList()
        val selected = if (entries.getOrNull(memoIndex)?.memoId == memoId) {
            memoIndex
        } else {
            entries.indexOfFirst { it.memoId == memoId }
        }
        return GalleryReelRequest(
            entries = entries,
            initialMemoIndex = selected.coerceAtLeast(0),
            initialImageIndex = if (selected < 0) 0 else imageIndex.coerceIn(0, entries[selected].imageUrls.lastIndex),
        )
    }
}
