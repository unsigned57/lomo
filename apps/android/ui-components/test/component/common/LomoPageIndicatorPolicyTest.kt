package com.lomo.ui.component.common

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class LomoPageIndicatorPolicyTest : UiComponentsFunSpec() {
    init {
        test("given zero pages when resolved then the indicator is hidden") {
            resolveLomoPageIndicatorState(current = 0, total = 0).variant shouldBe
                LomoPageIndicatorVariant.Hidden
        }

        test("given a single page when resolved then the indicator is hidden") {
            resolveLomoPageIndicatorState(current = 0, total = 1).variant shouldBe
                LomoPageIndicatorVariant.Hidden
        }

        test("given five pages when resolved then dots are used with the current page active") {
            val state = resolveLomoPageIndicatorState(current = 3, total = 5)

            state.variant shouldBe LomoPageIndicatorVariant.Dots
            state.activeIndex shouldBe 3
            state.pageCount shouldBe 5
        }

        test("given six pages when resolved then the compact variant is used") {
            resolveLomoPageIndicatorState(current = 0, total = 6).variant shouldBe
                LomoPageIndicatorVariant.Compact
        }

        test("given an out-of-range current page when resolved then the active index clamps") {
            val beyondLast = resolveLomoPageIndicatorState(current = 9, total = 4)
            val belowFirst = resolveLomoPageIndicatorState(current = -2, total = 4)

            beyondLast.activeIndex shouldBe 3
            belowFirst.activeIndex shouldBe 0
            beyondLast.shouldBeInstanceOf<LomoPageIndicatorState>()
        }
    }
}
