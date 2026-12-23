package com.lomo.ui.component.input

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe

class InputSheetHeaderLayoutPolicyTest : UiComponentsFunSpec() {
    init {
        test("given the compact card when the header resolves then the handle keeps its slot under a short inset") {
            assertSoftly {
                resolveInputSheetHandleSlotWidthPx(fraction = 0f, slotPx = 104f) shouldBe 104
                resolveInputSheetHeaderTopInsetPx(fraction = 0f, compactPx = 8f, expandedPx = 32f) shouldBe 8
            }
        }

        test("given the long form when the header resolves then the handle slot is gone and the inset is full") {
            assertSoftly {
                resolveInputSheetHandleSlotWidthPx(fraction = 1f, slotPx = 104f) shouldBe 0
                resolveInputSheetHeaderTopInsetPx(fraction = 1f, compactPx = 8f, expandedPx = 32f) shouldBe 32
            }
        }

        test("given spring overshoot when the header resolves then nothing leaves the two forms") {
            for (fraction in listOf(-0.2f, 0.5f, 1.3f)) {
                withClue("fraction=$fraction") {
                    val width = resolveInputSheetHandleSlotWidthPx(fraction = fraction, slotPx = 104f)
                    val inset = resolveInputSheetHeaderTopInsetPx(fraction = fraction, compactPx = 8f, expandedPx = 32f)
                    assertSoftly {
                        (width in 0..104) shouldBe true
                        (inset in 8..32) shouldBe true
                    }
                }
            }
            resolveInputSheetHandleSlotWidthPx(fraction = 0.5f, slotPx = 104f) shouldBe 52
        }
    }
}
