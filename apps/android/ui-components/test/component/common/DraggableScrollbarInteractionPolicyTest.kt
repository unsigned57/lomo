package com.lomo.ui.component.common

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe

class DraggableScrollbarInteractionPolicyTest : UiComponentsFunSpec() {
    init {
        test("dragging displays local thumb offset instead of external scroll offset") {
            resolveDisplayedThumbOffsetPx(
                isThumbDragged = true,
                isScrollInProgress = true,
                draggedThumbOffsetPx = 132f,
                directThumbOffsetPx = 96f,
                settledThumbOffsetPx = 84f,
            ) shouldBe (132f plusOrMinus 0.001f)
        }

        test("active scrolling displays direct thumb offset without spring lag") {
            resolveDisplayedThumbOffsetPx(
                isThumbDragged = false,
                isScrollInProgress = true,
                draggedThumbOffsetPx = 132f,
                directThumbOffsetPx = 96f,
                settledThumbOffsetPx = 84f,
            ) shouldBe (96f plusOrMinus 0.001f)
        }

        test("idle state displays settled thumb offset") {
            resolveDisplayedThumbOffsetPx(
                isThumbDragged = false,
                isScrollInProgress = false,
                draggedThumbOffsetPx = 132f,
                directThumbOffsetPx = 96f,
                settledThumbOffsetPx = 84f,
            ) shouldBe (84f plusOrMinus 0.001f)
        }

        test("track-local pointer projection preserves grab offset and clamps cleanly to rail bounds") {
            resolveThumbDragOffsetFromTrackPointer(
                pointerTrackY = 165f,
                grabOffsetInThumbPx = 15f,
                trackHeightPx = 400f,
                thumbExtentPx = 60f,
            ) shouldBe (150f plusOrMinus 0.001f)

            resolveThumbDragOffsetFromTrackPointer(
                pointerTrackY = 5f,
                grabOffsetInThumbPx = 20f,
                trackHeightPx = 400f,
                thumbExtentPx = 60f,
            ) shouldBe (0f plusOrMinus 0.001f)

            resolveThumbDragOffsetFromTrackPointer(
                pointerTrackY = 420f,
                grabOffsetInThumbPx = 15f,
                trackHeightPx = 400f,
                thumbExtentPx = 60f,
            ) shouldBe (340f plusOrMinus 0.001f)
        }
    }
}
