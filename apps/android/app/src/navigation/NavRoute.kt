package com.lomo.app.navigation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal object NavRouteSerialNames {
    const val MAIN = "main"
    const val SETTINGS = "settings"
    const val TRASH = "trash"
    const val SEARCH = "search"
    const val TAG = "tag"
    const val IMAGE_VIEWER = "imageViewer"
    const val DAILY_REVIEW = "dailyReview"
    const val GALLERY = "gallery"
    const val GALLERY_REEL = "galleryReel"
    const val STATISTICS = "statistics"
    const val SHARE = "share"
    const val SYNC_CENTER = "syncCenter"
    const val WORKSPACE_MIRROR = "workspaceMirror"
}

@Serializable
sealed interface NavRoute {
    @Serializable
    @SerialName(NavRouteSerialNames.MAIN)
    data object Main : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.SETTINGS)
    data object Settings : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.TRASH)
    data object Trash : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.SEARCH)
    data object Search : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.TAG)
    data class Tag(val tagName: String) : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.IMAGE_VIEWER)
    data class ImageViewer(
        val url: String,
        val payloadKey: String,
        val initialIndex: Int,
        val memoId: String? = null,
    ) : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.DAILY_REVIEW)
    data object DailyReview : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.GALLERY)
    data object Gallery : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.GALLERY_REEL)
    data class GalleryReel(val payloadKey: String, val initialMemoIndex: Int, val initialImageIndex: Int) : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.STATISTICS)
    data object Statistics : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.SHARE)
    data class Share(val payloadKey: String, val memoTimestamp: Long) : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.SYNC_CENTER)
    data object SyncCenter : NavRoute

    @Serializable
    @SerialName(NavRouteSerialNames.WORKSPACE_MIRROR)
    data object WorkspaceMirror : NavRoute
}
