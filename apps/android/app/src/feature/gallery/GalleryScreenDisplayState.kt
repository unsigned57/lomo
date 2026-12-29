package com.lomo.app.feature.gallery

import com.lomo.app.feature.main.GalleryUiMemosState

internal sealed interface GalleryScreenDisplayState {
    data object Loading : GalleryScreenDisplayState

    data object Empty : GalleryScreenDisplayState

    data class Grid(val memos: List<GalleryUiItem>) : GalleryScreenDisplayState
}

internal fun resolveGalleryScreenDisplayState(galleryState: GalleryUiMemosState): GalleryScreenDisplayState =
    when (galleryState) {
        GalleryUiMemosState.Loading -> GalleryScreenDisplayState.Loading

        is GalleryUiMemosState.Loaded -> if (galleryState.memos.isEmpty()) {
            GalleryScreenDisplayState.Empty
        } else {
            GalleryScreenDisplayState.Grid(galleryState.memos)
        }
    }
