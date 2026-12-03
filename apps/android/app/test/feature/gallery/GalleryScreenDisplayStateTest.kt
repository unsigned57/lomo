package com.lomo.app.feature.gallery

import com.lomo.app.feature.main.GalleryUiMemosState
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.GalleryImageGeometry
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf

/*
 * Behavior Contract:
 * The app renders a loaded gallery using the display dimensions in its page.
 * Loading and empty collections retain distinct screen states.
 *
 * Test Change Justification:
 * The size probe and entry gate have retired. A memo awaiting indexing now displays
 * at the stable default aspect, and a projection with dimensions supplies its own aspect.
 * The loading and empty assertions still describe the original collection states.
 */
class GalleryScreenDisplayStateTest : AppFunSpec() {
    init {
        test("initial gallery loading is not treated as true empty") {
            resolveGalleryScreenDisplayState(GalleryUiMemosState.Loading) shouldBe GalleryScreenDisplayState.Loading
        }

        test("loaded empty gallery is the only true empty state") {
            resolveGalleryScreenDisplayState(GalleryUiMemosState.Loaded(emptyList())) shouldBe
                GalleryScreenDisplayState.Empty
        }

        test("loaded memos without indexed dimensions display at the default aspect") {
            val memos = persistentListOf(galleryMemo("memo-with-image", "images/photo.jpg"))
            resolveGalleryScreenDisplayState(GalleryUiMemosState.Loaded(memos)) shouldBe
                GalleryScreenDisplayState.Grid(memos, persistentMapOf())
        }

        test("given projected dimensions when bitmaps are pending then the grid uses those dimensions") {
            val memo = galleryMemo("memo-with-image", "images/photo.jpg").copy(
                primaryImageGeometry = GalleryImageGeometry("images/photo.jpg", 120, 100, null),
            )
            val memos = persistentListOf(memo)
            resolveGalleryScreenDisplayState(GalleryUiMemosState.Loaded(memos)) shouldBe
                GalleryScreenDisplayState.Grid(memos, persistentMapOf("memo-with-image" to 1.2f))
        }

        test("given a truncated ThumbHash when decoded then its preview is omitted") {
            decodeThumbHashRgba(byteArrayOf(0, 0, 0, 7, 0)) shouldBe null
            decodeThumbHashRgba(byteArrayOf(0, 0, -128, 5, 0)) shouldBe null
        }
    }

    private fun galleryMemo(id: String, imageUrl: String): GalleryUiItem = GalleryUiItem(
        memoId = id,
        timestamp = 1L,
        updatedAt = 1L,
        dateKey = "2026_05_13",
        timePart = "",
        imageUrls = persistentListOf(imageUrl),
    )
}
