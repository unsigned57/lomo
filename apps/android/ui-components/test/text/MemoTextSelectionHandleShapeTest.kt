package com.lomo.ui.text

import androidx.compose.ui.geometry.Offset
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoTextSelectionHandleShapeTest : UiComponentsFunSpec() {
    init {
        test("anchor handle places shoulder square in the upper-right quadrant") {
            val geometry =
                memoTextSelectionHandleGeometry(
                    endpoint = MemoTextSelectionEndpointKind.Anchor,
                    visualSizePx = 44f,
                )

            geometry.circleCenter.x shouldBe 22f
            geometry.circleCenter.y shouldBe 22f
            geometry.circleRadius shouldBe 22f
            geometry.shoulderRect.left shouldBe 22f
            geometry.shoulderRect.top shouldBe 0f
            geometry.shoulderRect.right shouldBe 44f
            geometry.shoulderRect.bottom shouldBe 22f
        }

        test("focus handle places shoulder square in the upper-left quadrant") {
            val geometry =
                memoTextSelectionHandleGeometry(
                    endpoint = MemoTextSelectionEndpointKind.Focus,
                    visualSizePx = 44f,
                )

            geometry.circleCenter.x shouldBe 22f
            geometry.circleCenter.y shouldBe 22f
            geometry.circleRadius shouldBe 22f
            geometry.shoulderRect.left shouldBe 0f
            geometry.shoulderRect.top shouldBe 0f
            geometry.shoulderRect.right shouldBe 22f
            geometry.shoulderRect.bottom shouldBe 22f
        }

        test("geometry scales linearly with visual size") {
            val small = memoTextSelectionHandleGeometry(MemoTextSelectionEndpointKind.Anchor, 20f)
            val large = memoTextSelectionHandleGeometry(MemoTextSelectionEndpointKind.Anchor, 80f)

            (small.circleRadius * 4f) shouldBe large.circleRadius
            (small.shoulderRect.width * 4f) shouldBe large.shoulderRect.width
            (small.shoulderRect.height * 4f) shouldBe large.shoulderRect.height
        }

        test("touch top-left aligns visual handle centered horizontally over the anchor point") {
            val touchSizePx = 120f
            val visualSizePx = 44f

            val topLeft =
                resolveMemoTextSelectionHandleTopLeft(
                    anchorPositionPx = Offset(x = 200f, y = 80f),
                    touchSizePx = touchSizePx,
                    visualSizePx = visualSizePx,
                    endpoint = MemoTextSelectionEndpointKind.Anchor,
                )

            // Visual's right edge sits at the caret position.
            topLeft.x shouldBe (200f - visualSizePx - (touchSizePx - visualSizePx) / 2f).toInt()
            topLeft.y shouldBe 80
        }

        test("touch top-left aligns visual handle centered horizontally over the focus point") {
            val touchSizePx = 120f
            val visualSizePx = 44f

            val topLeft =
                resolveMemoTextSelectionHandleTopLeft(
                    anchorPositionPx = Offset(x = 200f, y = 80f),
                    touchSizePx = touchSizePx,
                    visualSizePx = visualSizePx,
                    endpoint = MemoTextSelectionEndpointKind.Focus,
                )

            // Visual's left edge sits at the caret position.
            topLeft.x shouldBe (200f - (touchSizePx - visualSizePx) / 2f).toInt()
            topLeft.y shouldBe 80
        }
    }
}
