package com.lomo.app.feature.gallery

import com.lomo.app.feature.main.GalleryUiMemosState
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.toPersistentMap

internal sealed interface GalleryScreenDisplayState {
    data object Loading : GalleryScreenDisplayState

    data object Empty : GalleryScreenDisplayState

    data class Grid(val memos: List<GalleryUiItem>, val aspectByMemoId: ImmutableMap<String, Float>) :
        GalleryScreenDisplayState
}

internal fun resolveGalleryScreenDisplayState(galleryState: GalleryUiMemosState): GalleryScreenDisplayState =
    when (galleryState) {
        GalleryUiMemosState.Loading -> GalleryScreenDisplayState.Loading

        is GalleryUiMemosState.Loaded ->
            when {
                galleryState.memos.isEmpty() -> GalleryScreenDisplayState.Empty

                else ->
                    GalleryScreenDisplayState.Grid(
                        memos = galleryState.memos,
                        aspectByMemoId = galleryState.memos.mapNotNull { item ->
                            item.primaryImageGeometry?.let { item.memoId to it.aspectRatio }
                        }.toMap().toPersistentMap(),
                    )
            }
    }
