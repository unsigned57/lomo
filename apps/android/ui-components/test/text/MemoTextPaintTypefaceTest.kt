package com.lomo.ui.text

import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

/*
 * Behavior Contract:
 * - Production scope: apps/android/ui-components/src/text/MemoTextPaint.kt
 * - Production scope: apps/android/ui-components/src/text/MemoTextDrawing.kt
 * - Production scope: apps/android/ui-components/src/text/MemoComposeParagraphText.kt
 * - Unit under test: MemoTextPaint typeface key collection and span typeface lookup.
 * - Owning layer: ui-components text renderer.
 * - Priority tier: P1.
 * - Capability: pre-resolve distinct (FontFamily, FontWeight, FontStyle) combinations from base
 *   TextStyle and AnnotatedString inline spans through Compose FontFamilyResolver so variable-font
 *   bold, italic, and monospace spans preserve full variation settings instead of falling back to
 *   single-weight Typeface.create synthesis.
 *
 * Scenarios:
 * - Given a paragraph with base regular text plus bold, italic, and monospace spans, when
 *   collectMemoSpanTypefaceKeys runs, then each distinct (fontFamily, fontWeight, fontStyle) key
 *   is extracted without duplicates.
 * - Given a span-aware typefaceResolver callback, when resolveMemoTypeface resolves base or
 *   inline-span styles, then the exact Typeface supplied by the resolver is returned directly.
 *
 * Observable outcomes: distinct MemoSpanTypefaceKey set and resolved Typeface identity per span.
 *
 * TDD proof:
 * - RED: `./kotlin test --include-module=ui-components --include-classes=com.lomo.ui.text.MemoTextPaintTypefaceTest`
 *   fails compilation until MemoSpanTypefaceKey, collectMemoSpanTypefaceKeys, and resolveMemoTypeface
 *   exist in MemoTextPaint.kt.
 * - GREEN: same command passes after wiring span-aware typeface lookup across MemoTextPaint,
 *   MemoTextDrawing, and MemoComposeParagraphText.
 *
 * Excludes: Android Canvas rasterization and FontFamilyResolver native asset decoding.
 */
class MemoTextPaintTypefaceTest : UiComponentsFunSpec() {
    init {
        test(
            "given base style and duplicate inline spans when collectMemoSpanTypefaceKeys runs then distinct style keys are collected",
        ) {
            val baseFamily = FontFamily.SansSerif
            val baseStyle =
                TextStyle(
                    fontFamily = baseFamily,
                    fontWeight = FontWeight.Normal,
                    fontStyle = FontStyle.Normal,
                )
            val text: AnnotatedString =
                buildAnnotatedString {
                    append("plain ")
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append("bold1 ")
                    }
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append("bold2 ")
                    }
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append("italic ")
                    }
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) {
                        append("code")
                    }
                }

            val keys = collectMemoSpanTypefaceKeys(text, baseStyle)

            keys shouldContainExactlyInAnyOrder
                listOf(
                    MemoSpanTypefaceKey(baseFamily, FontWeight.Normal, FontStyle.Normal),
                    MemoSpanTypefaceKey(baseFamily, FontWeight.Bold, FontStyle.Normal),
                    MemoSpanTypefaceKey(baseFamily, FontWeight.Normal, FontStyle.Italic),
                    MemoSpanTypefaceKey(FontFamily.Monospace, FontWeight.Normal, FontStyle.Normal),
                )
        }

        test(
            "given a typefaceResolver when resolveMemoTypeface resolves base and inline spans then resolved typefaces are used directly",
        ) {
            val customFamily = FontFamily.Serif
            val baseStyle =
                TextStyle(
                    fontFamily = customFamily,
                    fontWeight = FontWeight.Medium,
                    fontStyle = FontStyle.Normal,
                )
            val regularTypeface = mockk<Typeface>()
            val boldTypeface = mockk<Typeface>()
            val italicTypeface = mockk<Typeface>()
            val monoTypeface = mockk<Typeface>()
            val lookup: MemoSpanTypefaceResolver = { family, weight, style ->
                when {
                    family == FontFamily.Monospace -> monoTypeface
                    weight == FontWeight.Bold && style == FontStyle.Normal -> boldTypeface
                    style == FontStyle.Italic -> italicTypeface
                    family == customFamily && weight == FontWeight.Medium -> regularTypeface
                    else -> null
                }
            }

            baseStyle.resolveMemoTypeface(
                SpanStyle(),
                customTypeface = null,
                typefaceResolver = lookup,
            ) shouldBe regularTypeface
            baseStyle.resolveMemoTypeface(
                SpanStyle(fontWeight = FontWeight.Bold),
                customTypeface = null,
                typefaceResolver = lookup,
            ) shouldBe boldTypeface
            baseStyle.resolveMemoTypeface(
                SpanStyle(fontStyle = FontStyle.Italic),
                customTypeface = null,
                typefaceResolver = lookup,
            ) shouldBe italicTypeface
            baseStyle.resolveMemoTypeface(
                SpanStyle(fontFamily = FontFamily.Monospace),
                customTypeface = null,
                typefaceResolver = lookup,
            ) shouldBe monoTypeface
        }

        test("overlapping spans merge typeface, fontSize, color, and combined decorations") {
            val text =
                buildAnnotatedString {
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold, textDecoration = TextDecoration.Underline))
                    append("outer ")
                    pushStyle(SpanStyle(fontStyle = FontStyle.Italic, textDecoration = TextDecoration.LineThrough))
                    append("inner")
                    pop()
                    pop()
                }

            val outerResolved = text.resolveSpanStyle(0)
            outerResolved.fontWeight shouldBe FontWeight.Bold
            outerResolved.fontStyle shouldBe null
            outerResolved.textDecoration shouldBe TextDecoration.Underline

            val innerOffset = text.text.indexOf("inner")
            val innerResolved = text.resolveSpanStyle(innerOffset)
            innerResolved.fontWeight shouldBe FontWeight.Bold
            innerResolved.fontStyle shouldBe FontStyle.Italic
            innerResolved.textDecoration shouldBe
                TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))

            val keys =
                collectMemoSpanTypefaceKeys(
                    annotatedText = text,
                    baseStyle = TextStyle(fontFamily = FontFamily.SansSerif),
                )
            keys shouldContainExactlyInAnyOrder
                listOf(
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Normal, FontStyle.Normal),
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Normal),
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Italic),
                )
        }

        test("resolveSpanFontSizePx scales em against base fontSize and preserves explicit sp") {
            val baseStyle = TextStyle(fontSize = 16.sp)
            val density = Density(density = 2f, fontScale = 1f)

            baseStyle.resolveSpanFontSizePx(SpanStyle(), density) shouldBe 32f
            baseStyle.resolveSpanFontSizePx(SpanStyle(fontSize = 0.9f.em), density) shouldBe (32f * 0.9f)
            baseStyle.resolveSpanFontSizePx(SpanStyle(fontSize = 20.sp), density) shouldBe 40f
        }

        test("sweep-line segment builder coalesces adjacent metric spans and skips color-only spans") {
            val text =
                buildAnnotatedString {
                    withStyle(SpanStyle(background = Color.Yellow)) {
                        append("plain ")
                    }
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                    append("b1")
                    pushStyle(SpanStyle(color = Color.Red))
                    append("b2 ")
                    pop()
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append("bi")
                    }
                    pop()
                }

            val segments = mutableListOf<Triple<Int, Int, FontStyle?>>()
            forEachMetricSpanSegment(text) { start, end, _, weight, style, _ ->
                weight shouldBe FontWeight.Bold
                segments += Triple(start, end, style)
            }
            segments shouldContainExactly
                listOf(
                    Triple(6, 11, null),
                    Triple(11, 13, FontStyle.Italic),
                )

            val density = Density(2f, 1f)
            val baseStyle = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp)
            val paintRuns = resolveSpanPaintRuns(text, baseStyle, density, baseTextSizePx = 32f)
            // "b1" and "b2 " coalesce into a single run (separated only by a color-only span), plus "bi" = 2 runs.
            paintRuns shouldContainExactly
                listOf(
                    SpanPaintRun(6, 11, MemoSpanPaintKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Normal, 32f)),
                    SpanPaintRun(
                        11,
                        13,
                        MemoSpanPaintKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Italic, 32f),
                    ),
                )

            val colorOnly =
                buildAnnotatedString {
                    withStyle(SpanStyle(background = Color.Yellow)) {
                        append("highlighted")
                    }
                }
            val basePaint =
                mockk<TextPaint>().apply {
                    every { textSize } returns 32f
                    every { measureText(any<String>(), any<Int>(), any<Int>()) } answers {
                        val s = secondArg<Int>()
                        val e = thirdArg<Int>()
                        (e - s) * 10f
                    }
                }
            val measurer =
                AnnotatedMemoTextMeasurer(
                    annotatedText = colorOnly,
                    baseStyle = baseStyle,
                    density = density,
                    basePaint = basePaint,
                    typefaceResolver = { _, _, _ -> null },
                )
            measurer.measureText(colorOnly.text, 0, colorOnly.length) shouldBe (colorOnly.length * 10f)
            measurer.measureText("different", 0, 9) shouldBe 90f
            verify(atLeast = 1) { basePaint.measureText(colorOnly.text, 0, colorOnly.length) }
            verify(atLeast = 1) { basePaint.measureText("different", 0, 9) }
        }

        test("sweep-line handles 500 nested and disjoint spans with exact style resolution") {
            val nestCount = 250
            val disjointCount = 250
            val builder = AnnotatedString.Builder()
            repeat(nestCount) { idx ->
                val weight = if (idx % 2 == 0) FontWeight.Bold else FontWeight.Medium
                val style = if (idx == 0) FontStyle.Italic else null
                val family = if (idx == nestCount - 1) FontFamily.Monospace else null
                builder.pushStyle(
                    SpanStyle(
                        fontFamily = family,
                        fontWeight = weight,
                        fontStyle = style,
                    ),
                )
                builder.append("a")
            }
            builder.append("c")
            repeat(nestCount) {
                builder.append("b")
                builder.pop()
            }
            repeat(disjointCount) { idx ->
                builder.withStyle(
                    SpanStyle(
                        fontWeight = if (idx % 2 == 0) FontWeight.Bold else FontWeight.Medium,
                        fontStyle = if (idx % 3 == 0) FontStyle.Italic else null,
                    ),
                ) {
                    append("w$idx ")
                }
            }
            val largeText = builder.toAnnotatedString()
            val keys = collectMemoSpanTypefaceKeys(largeText, TextStyle(fontFamily = FontFamily.SansSerif))
            val runs =
                resolveSpanPaintRuns(
                    annotatedText = largeText,
                    baseStyle = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp),
                    density = Density(2f, 1f),
                    baseTextSizePx = 32f,
                )

            keys shouldContainExactlyInAnyOrder
                listOf(
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Normal, FontStyle.Normal),
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Italic),
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Medium, FontStyle.Italic),
                    MemoSpanTypefaceKey(FontFamily.Monospace, FontWeight.Medium, FontStyle.Italic),
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Normal),
                    MemoSpanTypefaceKey(FontFamily.SansSerif, FontWeight.Medium, FontStyle.Normal),
                )
            // Nested region: 249 opening chars + 1 innermost [249,252) + 248 closing [252..500),
            // then outermost closing [500,501) coalesces with disjoint idx=0 [501,504) (both Bold+Italic) -> 748 runs.
            runs.size shouldBe 748
            runs.first() shouldBe
                SpanPaintRun(0, 1, MemoSpanPaintKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Italic, 32f))
            // Innermost span (index 249..252 covers "a" + "c" + "b"): Monospace + Medium + inherited Italic from idx=0.
            runs[nestCount - 1] shouldBe
                SpanPaintRun(
                    nestCount - 1,
                    nestCount + 2,
                    MemoSpanPaintKey(FontFamily.Monospace, FontWeight.Medium, FontStyle.Italic, 32f),
                )
            // Immediately after innermost pops, reverts to idx=248 (248 % 2 == 0 -> SansSerif + Bold + inherited Italic).
            runs[nestCount] shouldBe
                SpanPaintRun(
                    nestCount + 2,
                    nestCount + 3,
                    MemoSpanPaintKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Italic, 32f),
                )
            // Unwinds back to outermost idx=0 [500,501) and coalesces with disjoint idx=0 [501,504) ("w0 ").
            val nestedEnd = nestCount * 2 + 1
            runs[nestCount * 2 - 2] shouldBe
                SpanPaintRun(
                    nestedEnd - 1,
                    nestedEnd + 3,
                    MemoSpanPaintKey(FontFamily.SansSerif, FontWeight.Bold, FontStyle.Italic, 32f),
                )
            // Second disjoint span ("w1 ") starts at nestedEnd + 3 with Medium + Normal.
            runs[nestCount * 2 - 1] shouldBe
                SpanPaintRun(
                    nestedEnd + 3,
                    nestedEnd + 6,
                    MemoSpanPaintKey(FontFamily.SansSerif, FontWeight.Medium, FontStyle.Normal, 32f),
                )
        }
    }
}
