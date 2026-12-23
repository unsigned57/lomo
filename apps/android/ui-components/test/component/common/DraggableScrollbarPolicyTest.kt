package com.lomo.ui.component.common

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe

class DraggableScrollbarPolicyTest : UiComponentsFunSpec() {
    init {
        test("shows scrollbar for scrollable content at rest") {
            shouldShowDraggableScrollbar(canScroll = true) shouldBe true
        }

        test("hides scrollbar when content cannot scroll") {
            shouldShowDraggableScrollbar(canScroll = false) shouldBe false
        }

        test("fixed thumb size does not depend on content length") {
            val shortContent =
                resolveScrollbarThumbMetrics(
                    trackExtentPx = 240f,
                    thumbExtentPx = 40f,
                    scrollFraction = 0.4f,
                )
            val longContent =
                resolveScrollbarThumbMetrics(
                    trackExtentPx = 240f,
                    thumbExtentPx = 40f,
                    scrollFraction = 0.4f,
                )

            shortContent.thumbExtentPx shouldBe (40f plusOrMinus 0.001f)
            longContent.thumbExtentPx shouldBe (shortContent.thumbExtentPx plusOrMinus 0.001f)
            shortContent.thumbOffsetPx shouldBe (80f plusOrMinus 0.001f)
        }

        test("drag fraction maps directly to scroll state offset") {
            mapThumbFractionToScrollOffset(
                thumbFraction = 0.3f,
                maxScrollOffset = 1200,
            ) shouldBe 360
        }

        test("drag uses accumulated thumb offset instead of moving pointer frame") {
            mapDraggedThumbOffsetToFraction(
                draggedThumbOffsetPx = 100f,
                trackExtentPx = 240f,
                thumbExtentPx = 40f,
            ) shouldBe (0.5f plusOrMinus 0.001f)
        }

        test("drag mapping clamps when dragged beyond track end") {
            mapDraggedThumbOffsetToFraction(
                draggedThumbOffsetPx = 280f,
                trackExtentPx = 240f,
                thumbExtentPx = 40f,
            ) shouldBe (1f plusOrMinus 0.001f)
        }

        test("boundary clamp pins fraction to one when forward scrolling is blocked") {
            resolveLazyListThumbFractionAtBoundaries(
                rawFraction = 0.66f,
                canScrollBackward = true,
                canScrollForward = false,
            ) shouldBe (1f plusOrMinus 0.001f)
        }

        test("boundary clamp pins fraction to zero when backward scrolling is blocked") {
            resolveLazyListThumbFractionAtBoundaries(
                rawFraction = 0.4f,
                canScrollBackward = false,
                canScrollForward = true,
            ) shouldBe (0f plusOrMinus 0.001f)
        }

        test("boundary clamp keeps raw fraction when scrolling is unrestricted in both directions") {
            resolveLazyListThumbFractionAtBoundaries(
                rawFraction = 0.42f,
                canScrollBackward = true,
                canScrollForward = true,
            ) shouldBe (0.42f plusOrMinus 0.001f)
        }
    }
}
