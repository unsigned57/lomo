package com.lomo.ui.text

import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.sp
import kotlin.math.ceil

private const val BOLD_WEIGHT_THRESHOLD = 600
private const val DEFAULT_MEMO_TEXT_SIZE_SP = 14

internal data class MemoLineMetrics(val lineHeightPx: Float, val baselinePx: Float)

internal class AndroidMemoTextMeasurer(private val paint: TextPaint) : MemoTextMeasurer {
    override fun measureText(text: String, start: Int, end: Int): Float = paint.measureText(text, start, end)
}

internal data class MemoSpanTypefaceKey(
    val fontFamily: FontFamily?,
    val fontWeight: FontWeight,
    val fontStyle: FontStyle,
)

internal typealias MemoSpanTypefaceResolver =
    (fontFamily: FontFamily?, weight: FontWeight, style: FontStyle) -> Typeface?

internal fun collectMemoSpanTypefaceKeys(
    annotatedText: AnnotatedString,
    baseStyle: TextStyle,
): Set<MemoSpanTypefaceKey> = buildSet {
    val baseWeight = baseStyle.fontWeight ?: FontWeight.Normal
    val baseFontStyle = baseStyle.fontStyle ?: FontStyle.Normal
    add(
        MemoSpanTypefaceKey(
            fontFamily = baseStyle.fontFamily,
            fontWeight = baseWeight,
            fontStyle = baseFontStyle,
        ),
    )
    if (annotatedText.spanStyles.isEmpty() || annotatedText.isEmpty()) return@buildSet
    forEachMetricSpanSegment(annotatedText) { _, _, spanFontFamily, spanFontWeight, spanFontStyle, _ ->
        add(
            MemoSpanTypefaceKey(
                fontFamily = spanFontFamily ?: baseStyle.fontFamily,
                fontWeight = spanFontWeight ?: baseWeight,
                fontStyle = spanFontStyle ?: baseFontStyle,
            ),
        )
    }
}

internal fun TextStyle.toBaseTextPaint(
    density: Density,
    customTypeface: Typeface? = null,
    typefaceResolver: MemoSpanTypefaceResolver? = null,
): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).also { paint ->
    paint.color = color.toArgb()
    paint.textSize = resolveFontSizePx(density)
    paint.typeface = resolvePlatformTypeface(customTypeface, typefaceResolver)
    paint.letterSpacing = 0f
}

internal data class MemoGlyphPaintKey(
    val colorArgb: Int,
    val textSizePx: Float,
    val typeface: Typeface,
    val underline: Boolean,
    val strikeThru: Boolean,
)

internal class MemoGlyphPaintContext(
    private val baseStyle: TextStyle,
    private val annotatedText: AnnotatedString,
    private val linkStyles: List<MemoUrlVisualStyle>,
    private val density: Density,
    private val baseLetterSpacingPx: Float,
    private val customTypeface: Typeface?,
    private val typefaceResolver: MemoSpanTypefaceResolver,
) {
    private val cache = HashMap<MemoGlyphPaintKey, TextPaint>(4)

    fun resolvePaint(offset: Int): TextPaint {
        val spanStyle = annotatedText.resolveSpanStyle(offset)
        val linkStyle = linkStyles.lastOrNull { offset >= it.start && offset < it.end }
        val textSizePx = baseStyle.resolveSpanFontSizePx(spanStyle, density)
        val key = MemoGlyphPaintKey(
            colorArgb = baseStyle.resolveGlyphColor(spanStyle, linkStyle).toArgb(),
            textSizePx = textSizePx,
            typeface = baseStyle.resolveMemoTypeface(spanStyle, customTypeface, typefaceResolver),
            underline = linkStyle?.isUnderlineText == true ||
                spanStyle.textDecoration?.contains(TextDecoration.Underline) == true,
            strikeThru = spanStyle.textDecoration?.contains(TextDecoration.LineThrough) == true,
        )
        return cache.getOrPut(key) {
            TextPaint(Paint.ANTI_ALIAS_FLAG).also { paint ->
                paint.color = key.colorArgb
                paint.textSize = key.textSizePx
                paint.typeface = key.typeface
                paint.letterSpacing = if (key.textSizePx > 0f) baseLetterSpacingPx / key.textSizePx else 0f
                paint.isUnderlineText = key.underline
                paint.isStrikeThruText = key.strikeThru
            }
        }
    }
}

internal fun TextStyle.resolveLineMetrics(density: Density, paint: TextPaint): MemoLineMetrics {
    val fontMetrics = paint.fontMetrics
    val naturalHeight = fontMetrics.descent - fontMetrics.ascent
    val lineHeight =
        with(density) {
            if (lineHeight == TextUnit.Unspecified) {
                naturalHeight
            } else {
                lineHeight.toPx().coerceAtLeast(naturalHeight)
            }
        }
    val baseline = -fontMetrics.ascent + (lineHeight - naturalHeight) / 2f
    return MemoLineMetrics(
        lineHeightPx = ceil(lineHeight),
        baselinePx = baseline,
    )
}

internal fun TextStyle.resolveMemoLetterSpacingPx(density: Density): Float = with(density) {
    when {
        letterSpacing == TextUnit.Unspecified -> 0f
        letterSpacing.type == TextUnitType.Sp -> letterSpacing.toPx()
        letterSpacing.type == TextUnitType.Em -> resolveFontSizePx(this) * letterSpacing.value
        else -> 0f
    }
}

internal fun TextStyle.resolvePlatformTypeface(
    customTypeface: Typeface? = null,
    typefaceResolver: MemoSpanTypefaceResolver? = null,
): Typeface = resolveMemoTypeface(SpanStyle(), customTypeface, typefaceResolver)

internal fun resolveMemoTypefaceStyle(weight: Int, italic: Boolean): Int = when {
    weight >= BOLD_WEIGHT_THRESHOLD && italic -> Typeface.BOLD_ITALIC
    weight >= BOLD_WEIGHT_THRESHOLD -> Typeface.BOLD
    italic -> Typeface.ITALIC
    else -> Typeface.NORMAL
}

internal fun TextStyle.resolveFontSizePx(density: Density): Float = with(density) {
    if (fontSize == TextUnit.Unspecified) {
        DEFAULT_MEMO_TEXT_SIZE_SP.sp.toPx()
    } else {
        fontSize.toPx()
    }
}

internal fun TextStyle.resolveSpanFontSizePx(spanStyle: SpanStyle, density: Density): Float {
    val basePx = resolveFontSizePx(density)
    val spanSize = spanStyle.fontSize
    if (spanSize == TextUnit.Unspecified) return basePx
    return with(density) {
        when (spanSize.type) {
            TextUnitType.Sp -> spanSize.toPx()
            TextUnitType.Em -> basePx * spanSize.value
            else -> basePx
        }
    }
}

internal fun TextStyle.resolveMemoTypeface(
    spanStyle: SpanStyle,
    customTypeface: Typeface? = null,
    typefaceResolver: MemoSpanTypefaceResolver? = null,
): Typeface {
    val resolvedFontFamily = spanStyle.fontFamily ?: fontFamily
    val resolvedFontStyle = spanStyle.fontStyle ?: fontStyle ?: FontStyle.Normal
    val resolvedFontWeight = spanStyle.fontWeight ?: fontWeight ?: FontWeight.Normal
    typefaceResolver?.invoke(resolvedFontFamily, resolvedFontWeight, resolvedFontStyle)?.let { return it }

    val italic = resolvedFontStyle == FontStyle.Italic
    val weight = resolvedFontWeight.weight

    val baseTypeface = if (resolvedFontFamily == FontFamily.Monospace) {
        Typeface.MONOSPACE
    } else {
        customTypeface ?: Typeface.SANS_SERIF
    }

    return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
        Typeface.create(baseTypeface, weight, italic)
    } else {
        Typeface.create(baseTypeface, resolveMemoTypefaceStyle(weight, italic))
    }
}

private fun TextStyle.resolveGlyphColor(spanStyle: SpanStyle, linkStyle: MemoUrlVisualStyle?): Color = when {
    linkStyle != null -> linkStyle.color
    spanStyle.color != Color.Unspecified -> spanStyle.color
    else -> color
}
