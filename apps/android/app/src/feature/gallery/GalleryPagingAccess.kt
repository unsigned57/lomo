package com.lomo.app.feature.gallery

/** Signal both ends of the visible composition to the paging source. */
internal fun galleryBandPagingIndex(band: GalleryMosaicLayout, memoIndexById: Map<String, Int>): Int =
    memoIndexById.getValue(band.tiles.last().memoId)

internal fun galleryBandFirstPagingIndex(band: GalleryMosaicLayout, memoIndexById: Map<String, Int>): Int =
    memoIndexById.getValue(band.tiles.first().memoId)
