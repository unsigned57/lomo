package com.lomo.domain.model

private const val GRID_PREVIEW_EDGE_PX = 320
private const val FULL_PREVIEW_EDGE_PX = 1024

enum class ImagePreviewTier(val longestEdgePx: Int) {
    Grid(GRID_PREVIEW_EDGE_PX),
    Preview(FULL_PREVIEW_EDGE_PX),
}

class ImagePreview(
    val contentId: String,
    val width: Int,
    val height: Int,
    val thumbHash: ByteArray,
    val bytes: ByteArray,
)
