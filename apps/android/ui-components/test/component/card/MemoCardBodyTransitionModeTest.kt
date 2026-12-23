package com.lomo.ui.component.card

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoCardBodyTransitionModeTest : UiComponentsFunSpec() {
    init {
        test("given shouldShowExpand is true when resolving transition mode then StateContentTransform is used") {
            resolveMemoCardBodyTransitionMode(shouldShowExpand = true) shouldBe
                MemoCardBodyTransitionMode.StateContentTransform
        }

        test("given shouldShowExpand is false when resolving transition mode then Snap is used") {
            resolveMemoCardBodyTransitionMode(shouldShowExpand = false) shouldBe
                MemoCardBodyTransitionMode.Snap
        }
    }
}
