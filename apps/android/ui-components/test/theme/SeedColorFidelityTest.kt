package com.lomo.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.lomo.domain.model.ContrastLevel
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe

class SeedColorFidelityTest : UiComponentsFunSpec() {
    init {
        test("given Klein blue when generating standard themes then primary container retains the selected color") {
            listOf(false, true).forEach { dark ->
                val colors = colorSchemeFromSeed(0xFF002FA7.toInt(), dark)
                colors.primaryContainer shouldBe Color(0xFF002FA7)
            }
        }

        test("given seed colors and contrast tiers when generating themes then primary text remains readable") {
            listOf(0xFF002FA7, 0xFFFF0000, 0xFF00FF00, 0xFF000000, 0xFFFFFFFF).forEach { seed ->
                listOf(false, true).forEach { dark ->
                    ContrastLevel.entries.forEach { contrast ->
                        val colors = colorSchemeFromSeed(seed.toInt(), dark, contrast)
                        contrastRatio(colors.onPrimary, colors.primary) shouldBeGreaterThanOrEqual 4.5
                        contrastRatio(colors.onPrimaryContainer, colors.primaryContainer) shouldBeGreaterThanOrEqual 4.5
                    }
                }
            }
        }
    }
}

private fun contrastRatio(foreground: Color, background: Color): Double {
    val a = foreground.luminance().toDouble()
    val b = background.luminance().toDouble()
    return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
}
