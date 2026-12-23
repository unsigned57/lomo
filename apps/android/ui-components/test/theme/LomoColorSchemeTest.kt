package com.lomo.ui.theme

import android.content.Context
import androidx.compose.material3.lightColorScheme
import com.lomo.domain.model.ColorPresetId
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.asOpaqueArgb
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk

class LomoColorSchemeTest : UiComponentsFunSpec() {
    // Context is only touched on the DynamicWallpaper path, which is out of scope here; the Preset / CustomSeed
    // paths never call it, so an unused framework mock is the right seam.
    private val context = mockk<Context>()

    init {
        test("preset color source resolves through the seed palette pipeline for light and dark") {
            listOf(false, true).forEach { isDark ->
                ColorPresetId.entries.forEach { preset ->
                    val resolved = resolveLomoColorScheme(context, ColorSource.Preset(preset), isDark)
                    val expected = colorSchemeFromSeed(preset.seedArgb, isDark)

                    resolved.primary shouldBe expected.primary
                    resolved.surface shouldBe expected.surface
                    resolved.onPrimaryContainer shouldBe expected.onPrimaryContainer
                }
            }
        }

        test("custom seed color source resolves through the seed palette pipeline") {
            val argb = asOpaqueArgb(0x336699)

            val resolved = resolveLomoColorScheme(context, ColorSource.CustomSeed(argb), isDark = false)
            val expected = colorSchemeFromSeed(argb, isDark = false)

            resolved.primary shouldBe expected.primary
            resolved.surface shouldBe expected.surface
        }

        test("resolved palette follows the selected source and is not the Material baseline default") {
            val forest = resolveLomoColorScheme(context, ColorSource.Preset(ColorPresetId.FOREST), isDark = false)
            val ocean = resolveLomoColorScheme(context, ColorSource.Preset(ColorPresetId.OCEAN), isDark = false)

            forest.primary shouldNotBe ocean.primary
            ocean.primary shouldNotBe lightColorScheme().primary
        }
    }
}
