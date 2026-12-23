package com.lomo.app.feature.settings

import androidx.core.graphics.ColorUtils
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.ColorPresetId
import com.lomo.domain.model.ColorSource
import io.kotest.matchers.floats.shouldBeExactly
import io.kotest.matchers.floats.shouldBeGreaterThanOrEqual
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlin.math.abs
import kotlin.random.Random

class SettingsColorPaletteColorConversionTest : AppFunSpec() {
    init {
        test("given representative argb when converting to hsl then components equal the pinned contract") {
            goldenArgbToHsl.forEach { (argb, expectedHsl) ->
                val actual = FloatArray(HSL_COMPONENTS)
                ColorUtils.RGBToHSL(
                    (argb shr RED_SHIFT) and CHANNEL_MASK,
                    (argb shr GREEN_SHIFT) and CHANNEL_MASK,
                    argb and CHANNEL_MASK,
                    actual,
                )

                actual[0] shouldBeExactly expectedHsl[0]
                actual[1] shouldBeExactly expectedHsl[1]
                actual[2] shouldBeExactly expectedHsl[2]
            }
        }

        test("given pinned argb outputs when converting back to hsl then sliders recover within quantization noise") {
            goldenHslToArgb
                .filter { (hsl, _) -> hsl[1] > 0f && hsl[2] > 0f && hsl[2] < 1f }
                .forEach { (hsl, argb) ->
                    val recovered = FloatArray(HSL_COMPONENTS)
                    ColorUtils.RGBToHSL(
                        (argb shr RED_SHIFT) and CHANNEL_MASK,
                        (argb shr GREEN_SHIFT) and CHANNEL_MASK,
                        argb and CHANNEL_MASK,
                        recovered,
                    )

                    val expectedHue = hsl[0] % HUE_DEGREES
                    abs(recovered[0] - expectedHue) shouldBeLessThanOrEqual HUE_RECOVERY_TOLERANCE
                    abs(recovered[1] - hsl[1]) shouldBeLessThanOrEqual FRACTION_RECOVERY_TOLERANCE
                    abs(recovered[2] - hsl[2]) shouldBeLessThanOrEqual LIGHTNESS_RECOVERY_TOLERANCE
                }
        }

        test("given achromatic seeds when converting to hsl then hue and saturation are zero") {
            listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF808080.toInt(), 0xFF010101.toInt())
                .forEach { argb ->
                    val hsl = FloatArray(HSL_COMPONENTS)
                    ColorUtils.RGBToHSL(
                        (argb shr RED_SHIFT) and CHANNEL_MASK,
                        (argb shr GREEN_SHIFT) and CHANNEL_MASK,
                        argb and CHANNEL_MASK,
                        hsl,
                    )

                    hsl[0] shouldBeExactly 0f
                    hsl[1] shouldBeExactly 0f
                }
        }

        test("given the pinned contract then every output seed is opaque") {
            goldenHslToArgb.forEach { (_, argb) ->
                (argb ushr ALPHA_SHIFT) shouldBe OPAQUE_ALPHA
            }
        }

        test("given hue at the slider maximum then the pinned output equals hue zero") {
            val atZero = goldenHslToArgb.first { (hsl, _) -> hsl[0] == 0f && hsl[1] == 1f && hsl[2] == 0.5f }
            val atMax = goldenHslToArgb.first { (hsl, _) -> hsl[0] == 360f && hsl[1] == 1f && hsl[2] == 0.5f }
            atMax.second shouldBe atZero.second
        }

        test("parseHexColorInput classifies valid, incomplete, and invalid hex inputs accurately") {
            parseHexColorInput("#4f63d6") shouldBe HexColorParseResult.Valid(0xFF4F63D6.toInt())
            parseHexColorInput("  00FF80  ") shouldBe HexColorParseResult.Valid(0xFF00FF80.toInt())
            parseHexColorInput("") shouldBe HexColorParseResult.Incomplete
            parseHexColorInput("#") shouldBe HexColorParseResult.Incomplete
            parseHexColorInput("#4F63") shouldBe HexColorParseResult.Incomplete
            parseHexColorInput("#4F63ZZ") shouldBe HexColorParseResult.Invalid
            parseHexColorInput("#1234567") shouldBe HexColorParseResult.Invalid
        }

        test("shouldUseDarkContentOnColor picks dark ink on light colors and light ink on dark colors") {
            shouldUseDarkContentOnColor(0xFFFFFFFF.toInt()) shouldBe true
            shouldUseDarkContentOnColor(0xFFFFEB3B.toInt()) shouldBe true
            shouldUseDarkContentOnColor(0xFF000000.toInt()) shouldBe false
            shouldUseDarkContentOnColor(0xFF4F63D6.toInt()) shouldBe false
        }

        test("isContrastAdjustable disables contrast only for active dynamic wallpaper on Android 12+") {
            isContrastAdjustable(ColorSource.DynamicWallpaper, isPreviewingCustom = false, sdkInt = 31) shouldBe false
            isContrastAdjustable(ColorSource.DynamicWallpaper, isPreviewingCustom = true, sdkInt = 31) shouldBe true
            isContrastAdjustable(ColorSource.DynamicWallpaper, isPreviewingCustom = false, sdkInt = 30) shouldBe true
            isContrastAdjustable(
                ColorSource.Preset(ColorPresetId.OCEAN),
                isPreviewingCustom = false,
                sdkInt = 34,
            ) shouldBe true
            isContrastAdjustable(
                ColorSource.CustomSeed(0xFF4F63D6.toInt()),
                isPreviewingCustom = false,
                sdkInt = 34,
            ) shouldBe true
        }

        test("isCustomSeedAlreadyApplied ignores alpha bits and matches custom seeds only") {
            isCustomSeedAlreadyApplied(
                activeSource = ColorSource.CustomSeed(0xFF4F63D6.toInt()),
                currentCustomSeedArgb = 0x004F63D6,
            ) shouldBe true
            isCustomSeedAlreadyApplied(
                activeSource = ColorSource.CustomSeed(0xFF4F63D6.toInt()),
                currentCustomSeedArgb = 0xFF3F7D44.toInt(),
            ) shouldBe false
            isCustomSeedAlreadyApplied(
                activeSource = ColorSource.Preset(ColorPresetId.INDIGO),
                currentCustomSeedArgb = 0xFF4F63D6.toInt(),
            ) shouldBe false
        }

        test("generateRandomSeedHsl returns vibrant bounded HSL seed coordinates") {
            val seeded = Random(42)
            repeat(25) {
                val hsl = generateRandomSeedHsl(seeded)
                hsl.size shouldBe 3
                hsl[0] shouldBeGreaterThanOrEqual 0f
                hsl[0] shouldBeLessThan 360f
                hsl[1] shouldBeGreaterThanOrEqual 0.48f
                hsl[1] shouldBeLessThanOrEqual 0.85f
                hsl[2] shouldBeGreaterThanOrEqual 0.40f
                hsl[2] shouldBeLessThanOrEqual 0.60f
            }
        }
    }
}

private const val HSL_COMPONENTS = 3
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8
private const val ALPHA_SHIFT = 24
private const val CHANNEL_MASK = 0xFF
private const val OPAQUE_ALPHA = 0xFF
private const val HUE_DEGREES = 360f

// 8-bit quantization noise floor measured from the oracle: maxDeltaH=1.0, maxDeltaS=0.0029,
// maxDeltaL=0.001 over the chromatic golden grid; bounds keep a small margin above it.
private const val HUE_RECOVERY_TOLERANCE = 1.1f
private const val FRACTION_RECOVERY_TOLERANCE = 0.004f
private const val LIGHTNESS_RECOVERY_TOLERANCE = 0.0015f

/** Golden outputs of ColorUtils.colorToHSL, generated from androidx.core:core:1.18.0 bytecode. */
private val goldenArgbToHsl: List<Pair<Int, FloatArray>> =
    listOf(
        0xFF000000.toInt() to floatArrayOf(0f, 0f, 0f),
        0xFFFFFFFF.toInt() to floatArrayOf(0f, 0f, 1f),
        0xFF808080.toInt() to floatArrayOf(0f, 0f, 0.501960814f),
        0xFF7F7F7F.toInt() to floatArrayOf(0f, 0f, 0.498039216f),
        0xFF010101.toInt() to floatArrayOf(0f, 0f, 0.00392156886f),
        0xFFFF0000.toInt() to floatArrayOf(0f, 1f, 0.5f),
        0xFF00FF00.toInt() to floatArrayOf(120f, 1f, 0.5f),
        0xFF0000FF.toInt() to floatArrayOf(240f, 1f, 0.5f),
        0xFFFFFF00.toInt() to floatArrayOf(60f, 1f, 0.5f),
        0xFF00FFFF.toInt() to floatArrayOf(180f, 1f, 0.5f),
        0xFFFF00FF.toInt() to floatArrayOf(300f, 1f, 0.5f),
        0xFF4F63D6.toInt() to floatArrayOf(231.111115f, 0.622119844f, 0.574509799f),
        0xFF010203.toInt() to floatArrayOf(210f, 0.5f, 0.00784313772f),
        0x004F63D6 to floatArrayOf(231.111115f, 0.622119844f, 0.574509799f), // alpha ignored
    )

/** Golden outputs of ColorUtils.HSLToColor, generated from androidx.core:core:1.18.0 bytecode. */
private val goldenHslToArgb: List<Pair<FloatArray, Int>> =
    listOf(
        floatArrayOf(0f, 0f, 0f) to 0xFF000000.toInt(),
        floatArrayOf(0f, 0f, 0.25f) to 0xFF404040.toInt(),
        floatArrayOf(0f, 0f, 0.5f) to 0xFF808080.toInt(),
        floatArrayOf(0f, 0f, 0.75f) to 0xFFBFBFBF.toInt(),
        floatArrayOf(0f, 0f, 1f) to 0xFFFFFFFF.toInt(),
        floatArrayOf(0f, 0.25f, 0.25f) to 0xFF503030.toInt(),
        floatArrayOf(0f, 0.5f, 0.5f) to 0xFFBF4040.toInt(),
        floatArrayOf(0f, 0.75f, 0.75f) to 0xFFEF8F8F.toInt(),
        floatArrayOf(0f, 1f, 0.25f) to 0xFF800000.toInt(),
        floatArrayOf(0f, 1f, 0.5f) to 0xFFFF0000.toInt(),
        floatArrayOf(0f, 1f, 0.75f) to 0xFFFF8080.toInt(),
        floatArrayOf(30f, 0.25f, 0.5f) to 0xFF9F8060.toInt(),
        floatArrayOf(30f, 1f, 0.5f) to 0xFFFF8000.toInt(),
        floatArrayOf(60f, 1f, 0.5f) to 0xFFFFFF00.toInt(),
        floatArrayOf(120f, 0.25f, 0.5f) to 0xFF609F60.toInt(),
        floatArrayOf(120f, 1f, 0.5f) to 0xFF00FF00.toInt(),
        floatArrayOf(180f, 0.5f, 0.5f) to 0xFF40BFBF.toInt(),
        floatArrayOf(180f, 1f, 0.5f) to 0xFF00FFFF.toInt(),
        floatArrayOf(210f, 0.25f, 0.5f) to 0xFF60809F.toInt(),
        floatArrayOf(210f, 0.75f, 0.25f) to 0xFF104070.toInt(),
        floatArrayOf(240f, 1f, 0.5f) to 0xFF0000FF.toInt(),
        floatArrayOf(300f, 0.75f, 0.5f) to 0xFFDF20DF.toInt(),
        floatArrayOf(300f, 1f, 0.5f) to 0xFFFF00FF.toInt(),
        floatArrayOf(359f, 1f, 0.5f) to 0xFFFF0004.toInt(),
        floatArrayOf(360f, 0.25f, 0.5f) to 0xFF9F6060.toInt(),
        floatArrayOf(360f, 1f, 0.5f) to 0xFFFF0000.toInt(),
    )
