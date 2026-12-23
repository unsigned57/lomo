package com.lomo.ui.component.input

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe

class InputEditorCanvasHeightPolicyTest : UiComponentsFunSpec() {
    init {
        val compactMin = 120
        val compactMax = 240
        val available = 1_400

        test("given the compact form when the canvas range resolves then text wraps between the line bounds") {
            resolveInputEditorCanvasHeightRange(
                0f,
                compactMin,
                compactMax,
                contentPx = 180,
                availablePx = available,
            ) shouldBe
                InputEditorCanvasHeightRange(minPx = compactMin, maxPx = compactMax)
        }

        test("given the long-form when the canvas range resolves then the canvas fills the available height") {
            resolveInputEditorCanvasHeightRange(
                1f,
                compactMin,
                compactMax,
                contentPx = 180,
                availablePx = available,
            ) shouldBe
                InputEditorCanvasHeightRange(minPx = available, maxPx = available)
        }

        test("given text of any length when expansion advances in small steps then the canvas moves uniformly") {
            for (contentPx in listOf(48, 180, 900)) {
                val start = contentPx.coerceIn(compactMin, compactMax)
                val share = (available - start) / 100
                var previous = realizedCanvasHeight(0f, compactMin, compactMax, contentPx, available)
                withClue("content=$contentPx starts at its compact height") { previous shouldBe start }
                for (step in 1..100) {
                    val current = realizedCanvasHeight(step / 100f, compactMin, compactMax, contentPx, available)
                    withClue("content=$contentPx expansion=${step / 100f} previous=$previous current=$current") {
                        (current - previous) shouldBeInRange (share - 1)..(share + 1)
                    }
                    previous = current
                }
                withClue("content=$contentPx ends at the available height") { previous shouldBe available }
            }
        }

        test("given a window shorter than the compact minimum when the range resolves then it stays inside the space") {
            val cramped = 80
            for (expansion in listOf(0f, 0.5f, 1f)) {
                val range = resolveInputEditorCanvasHeightRange(
                    expansion,
                    compactMin,
                    compactMax,
                    contentPx = 180,
                    availablePx = cramped,
                )
                withClue("expansion=$expansion range=$range") {
                    assertSoftly {
                        range.maxPx shouldBeLessThanOrEqual cramped
                        range.minPx shouldBeLessThanOrEqual range.maxPx
                        range.minPx shouldBeGreaterThanOrEqual 0
                    }
                }
            }
        }

        test(
            "given a spring sample outside the unit interval when the range resolves then it stays between the forms",
        ) {
            resolveInputEditorCanvasHeightRange(
                1.003f,
                compactMin,
                compactMax,
                contentPx = 180,
                availablePx = available,
            ) shouldBe
                InputEditorCanvasHeightRange(minPx = available, maxPx = available)
            resolveInputEditorCanvasHeightRange(
                -0.002f,
                compactMin,
                compactMax,
                contentPx = 180,
                availablePx = available,
            ) shouldBe
                InputEditorCanvasHeightRange(minPx = compactMin, maxPx = compactMax)
        }
    }
}

/** The text field measures its content inside the range: this is the height the user sees. */
private fun realizedCanvasHeight(
    expansion: Float,
    compactMin: Int,
    compactMax: Int,
    contentPx: Int,
    available: Int,
): Int {
    val range = resolveInputEditorCanvasHeightRange(expansion, compactMin, compactMax, contentPx, available)
    return contentPx.coerceIn(range.minPx, range.maxPx)
}
