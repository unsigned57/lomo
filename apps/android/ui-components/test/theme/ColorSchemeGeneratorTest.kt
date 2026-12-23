package com.lomo.ui.theme

import androidx.compose.ui.graphics.Color
import com.lomo.domain.model.ColorPresetId
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.asOpaqueArgb
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class ColorSchemeGeneratorTest : UiComponentsFunSpec() {
    init {
        test("same seed and theme produce identical schemes") {
            val seed = ColorPresetId.INDIGO.seedArgb
            val a = colorSchemeFromSeed(seed, isDark = false)
            val b = colorSchemeFromSeed(seed, isDark = false)
            a.primary shouldBe b.primary
            a.surface shouldBe b.surface
            a.onPrimaryContainer shouldBe b.onPrimaryContainer
        }

        test("light and dark seed-derived schemes differ in surface and primary") {
            val seed = ColorPresetId.OCEAN.seedArgb
            val light = colorSchemeFromSeed(seed, isDark = false)
            val dark = colorSchemeFromSeed(seed, isDark = true)
            light.primary shouldNotBe dark.primary
            light.surface shouldNotBe dark.surface
        }

        test("derived colours are fully opaque") {
            ColorPresetId.entries.forEach { preset ->
                val light = colorSchemeFromSeed(preset.seedArgb, isDark = false)
                val dark = colorSchemeFromSeed(preset.seedArgb, isDark = true)
                listOf(light.primary, light.surface, light.onPrimary, dark.primary, dark.surface).forEach { color ->
                    color.opaqueAlpha() shouldBe Color.Black.opaqueAlpha()
                }
            }
        }

        test("DynamicWallpaper falls back to Indigo seed when no platform extraction is available") {
            ColorSource.DynamicWallpaper.resolvePresetSeedArgb() shouldBe ColorPresetId.INDIGO.seedArgb
        }

        test("Preset and CustomSeed resolve to their declared ARGB values") {
            ColorSource.Preset(ColorPresetId.FOREST).resolvePresetSeedArgb() shouldBe ColorPresetId.FOREST.seedArgb
            ColorSource.CustomSeed(asOpaqueArgb(0x123456)).resolvePresetSeedArgb() shouldBe 0xFF123456.toInt()
        }
    }
}

private fun Color.opaqueAlpha(): Float = alpha
