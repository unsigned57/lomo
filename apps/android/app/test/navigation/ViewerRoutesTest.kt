package com.lomo.app.navigation

import com.lomo.app.feature.gallery.GallerySelection
import com.lomo.app.feature.gallery.GalleryUiItem
import com.lomo.app.feature.image.createImageViewerRequest
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.imageMemoFixture
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.toImmutableList

class ViewerRoutesTest : AppFunSpec() {
    init {
        test("reopening a viewer retains the clicked photo and the note's tags until the route expires") {
            var now = 0L
            val routes = ViewerRoutes { now }
            val note = imageMemoFixture()
            val route = routes.openImage(createImageViewerRequest(note, "b.jpg"))
            val first = routes.image(route).shouldNotBeNull()
            first.imageUrls[first.initialIndex] shouldBe "b.jpg"
            routes.image(route)?.memo?.tags shouldBe note.tags
            now = 600_001L
            routes.image(route) shouldBe null
        }

        test("a reordered gallery opens the selected note and clamps a removed photo to the last remaining image") {
            val routes = ViewerRoutes()
            val route = routes.openGallery(GallerySelection("trip", 1, 2))
            val selection = routes.selection(route).shouldNotBeNull()
            selection.request(emptyList()) shouldBe null
            val page = listOf(memo("trip", "a", "b"), memo("home", "c"))
            val reel = selection.request(page).shouldNotBeNull()
            val entry = reel.entries[reel.initialMemoIndex]
            entry.memoId shouldBe "trip"
            entry.imageUrls[reel.initialImageIndex] shouldBe "b"
            val next = selection.request(page.reversed()).shouldNotBeNull()
            next.entries[next.initialMemoIndex].memoId shouldBe "trip"
        }

        test("a removed gallery note falls back to the first available photo") {
            val routes = ViewerRoutes()
            val route = routes.openGallery(GallerySelection("deleted", 3, 2))
            val next = routes.selection(route).shouldNotBeNull().request(
                listOf(memo("no longer has photos"), memo("other", "x", "y", "z")),
            ).shouldNotBeNull()
            next.entries[next.initialMemoIndex].memoId shouldBe "other"
            next.initialImageIndex shouldBe 0
        }

        test("gallery keeps the last 64 recently opened routes for at most ten minutes") {
            var now = 0L
            val routes = ViewerRoutes { now }
            val entries = List(64) { routes.openGallery(GallerySelection("item-$it", it, 0)) }
            routes.selection(entries.first())?.memoId shouldBe "item-0"
            now = 10L
            val latest = routes.openGallery(GallerySelection("new", 0, 0))
            routes.selection(entries[1]) shouldBe null
            routes.selection(entries.first())?.memoId shouldBe "item-0"
            now = 600_001L
            routes.selection(entries.first()) shouldBe null
            routes.selection(latest)?.memoId shouldBe "new"
        }
    }

    private fun memo(id: String, vararg images: String) = GalleryUiItem(
        memoId = id,
        timestamp = 10L,
        updatedAt = 10L,
        dateKey = "2026_04_03",
        timePart = "09:10",
        imageUrls = images.toList().toImmutableList(),
    )
}
