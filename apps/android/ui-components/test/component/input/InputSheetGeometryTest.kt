package com.lomo.ui.component.input

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import kotlin.math.abs

class InputSheetGeometryTest : UiComponentsFunSpec() {
    init {
        val statusBar = 24.dp

        test("given a phone-width window when geometry resolves then the long-form surface bleeds edge to edge") {
            val geometry = resolveInputSheetGeometry(containerWidth = 411.dp, statusBarTop = statusBar)

            assertSoftly {
                geometry.compact shouldBe
                    InputSheetFormGeometry(
                        width = 411.dp,
                        cornerRadius = 28.dp,
                        topGap = statusBar,
                        contentTopInset = 0.dp,
                    )
                geometry.expanded shouldBe
                    InputSheetFormGeometry(
                        width = 411.dp,
                        cornerRadius = 0.dp,
                        topGap = 0.dp,
                        contentTopInset = statusBar,
                    )
            }
        }

        test("given a tablet-width window when geometry resolves then both forms are one centered rounded card") {
            val geometry = resolveInputSheetGeometry(containerWidth = 1_280.dp, statusBarTop = statusBar)
            val card = InputSheetFormGeometry(
                width = 640.dp,
                cornerRadius = 28.dp,
                topGap = statusBar + 24.dp,
                contentTopInset = 0.dp,
            )

            assertSoftly {
                geometry.compact shouldBe card
                geometry.expanded shouldBe card
            }
        }

        test(
            "given windows around the bottom-sheet width when geometry resolves then both forms share one fitting width",
        ) {
            for (width in listOf(360.dp, 600.dp, 640.dp, 641.dp, 700.dp, 900.dp)) {
                val geometry = resolveInputSheetGeometry(containerWidth = width, statusBarTop = statusBar)
                withClue("container=$width geometry=$geometry") {
                    geometry.expanded.width shouldBe geometry.compact.width
                    geometry.compact.width shouldBeLessThanOrEqualTo width
                    geometry.compact.width shouldBeLessThanOrEqualTo 640.dp
                }
            }
        }

        test(
            "given a phone morph sample when geometry interpolates then the content top edge stays on the status bar line",
        ) {
            val geometry = resolveInputSheetGeometry(containerWidth = 411.dp, statusBarTop = statusBar)
            for (step in 0..20) {
                val sample = geometry.at(step / 20f)
                withClue("sample=$sample") {
                    (sample.topGap + sample.contentTopInset).isCloseTo(statusBar) shouldBe true
                }
            }
        }

        test("given spring samples outside the unit interval when geometry interpolates then values stay legal") {
            val geometry = resolveInputSheetGeometry(containerWidth = 411.dp, statusBarTop = statusBar)

            assertSoftly {
                geometry.at(1.0004f) shouldBe geometry.expanded
                geometry.at(-0.0003f) shouldBe geometry.compact
                geometry.at(1.0004f).cornerRadius shouldBeGreaterThanOrEqualTo 0.dp
                geometry.at(-0.0003f).contentTopInset shouldBeGreaterThanOrEqualTo 0.dp
            }
        }
    }
}

private fun Dp.isCloseTo(other: Dp): Boolean = abs(value - other.value) < 0.01f
