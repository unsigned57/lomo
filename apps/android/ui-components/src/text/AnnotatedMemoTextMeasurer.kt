package com.lomo.ui.text

import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import java.util.TreeMap

internal class AnnotatedMemoTextMeasurer(
    private val annotatedText: AnnotatedString,
    baseStyle: TextStyle,
    density: Density,
    private val basePaint: TextPaint,
    customTypeface: Typeface? = null,
    typefaceResolver: MemoSpanTypefaceResolver,
) : MemoTextMeasurer {
    private val runs: List<SpanMeasureRun> =
        buildSpanMeasureRuns(
            annotatedText = annotatedText,
            baseStyle = baseStyle,
            density = density,
            basePaint = basePaint,
            customTypeface = customTypeface,
            typefaceResolver = typefaceResolver,
        )

    override fun measureText(text: String, start: Int, end: Int): Float {
        // Only the original text owns the spans. A separately measured ellipsis uses the base paint.
        if (runs.isEmpty() || start >= end || !referentialEqualityPolicy<String>().equivalent(
                text,
                annotatedText.text,
            )
        ) {
            return basePaint.measureText(text, start, end)
        }
        var totalWidth = 0f
        var cursor = start
        var runIndex = firstRunIndexEndingAfter(start)
        while (runIndex < runs.size && cursor < end) {
            val run = runs[runIndex]
            if (run.start >= end) {
                break
            }
            if (run.end > cursor) {
                if (cursor < run.start) {
                    totalWidth += basePaint.measureText(text, cursor, run.start)
                    cursor = run.start
                }
                val sliceEnd = minOf(end, run.end)
                totalWidth += run.paint.measureText(text, cursor, sliceEnd)
                cursor = sliceEnd
            }
            runIndex++
        }
        if (cursor < end) {
            totalWidth += basePaint.measureText(text, cursor, end)
        }
        return totalWidth
    }

    private fun firstRunIndexEndingAfter(start: Int): Int {
        var low = 0
        var high = runs.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (runs[mid].end <= start) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }
}

internal data class MemoSpanPaintKey(
    val fontFamily: FontFamily?,
    val fontWeight: FontWeight,
    val fontStyle: FontStyle,
    val fontSizePx: Float,
)

internal data class SpanPaintRun(val start: Int, val end: Int, val key: MemoSpanPaintKey)

private data class SpanMeasureRun(val start: Int, val end: Int, val paint: TextPaint)

private data class IndexedMetricSpan(val order: Int, val start: Int, val end: Int, val style: SpanStyle)

internal fun resolveSpanPaintRuns(
    annotatedText: AnnotatedString,
    baseStyle: TextStyle,
    density: Density,
    baseTextSizePx: Float,
): List<SpanPaintRun> {
    if (annotatedText.spanStyles.isEmpty() || annotatedText.isEmpty()) return emptyList()

    val baseKey = baseStyle.toBasePaintKey(density, baseTextSizePx)
    val runs = mutableListOf<SpanPaintRun>()
    forEachMetricSpanSegment(annotatedText) { segStart, segEnd, fontFamily, fontWeight, fontStyle, fontSize ->
        val fontSizePx =
            if (fontSize == TextUnit.Unspecified) {
                baseKey.fontSizePx
            } else {
                baseStyle.resolveSpanFontSizePx(SpanStyle(fontSize = fontSize), density)
            }
        val key =
            MemoSpanPaintKey(
                fontFamily = fontFamily ?: baseStyle.fontFamily,
                fontWeight = fontWeight ?: baseKey.fontWeight,
                fontStyle = fontStyle ?: baseKey.fontStyle,
                fontSizePx = fontSizePx,
            )
        if (key != baseKey) {
            appendOrCoalescePaintRun(runs, segStart, segEnd, key)
        }
    }
    return runs
}

private fun buildSpanMeasureRuns(
    annotatedText: AnnotatedString,
    baseStyle: TextStyle,
    density: Density,
    basePaint: TextPaint,
    customTypeface: Typeface?,
    typefaceResolver: MemoSpanTypefaceResolver,
): List<SpanMeasureRun> {
    val keyRuns = resolveSpanPaintRuns(annotatedText, baseStyle, density, basePaint.textSize)
    if (keyRuns.isEmpty()) return emptyList()

    val paintCache = HashMap<MemoSpanPaintKey, TextPaint>()
    val runs = ArrayList<SpanMeasureRun>(keyRuns.size)
    for (run in keyRuns) {
        val runPaint =
            resolveOrCreateSpanPaint(
                paintCache = paintCache,
                key = run.key,
                baseStyle = baseStyle,
                basePaint = basePaint,
                customTypeface = customTypeface,
                typefaceResolver = typefaceResolver,
            )
        val last = runs.lastOrNull()
        if (last != null && last.end == run.start && last.paint === runPaint) {
            runs[runs.lastIndex] = last.copy(end = run.end)
        } else {
            runs += SpanMeasureRun(start = run.start, end = run.end, paint = runPaint)
        }
    }
    return runs
}

private fun appendOrCoalescePaintRun(
    runs: MutableList<SpanPaintRun>,
    segStart: Int,
    segEnd: Int,
    key: MemoSpanPaintKey,
) {
    val last = runs.lastOrNull()
    if (last != null && last.end == segStart && last.key == key) {
        runs[runs.lastIndex] = last.copy(end = segEnd)
    } else {
        runs += SpanPaintRun(start = segStart, end = segEnd, key = key)
    }
}

private fun resolveOrCreateSpanPaint(
    paintCache: HashMap<MemoSpanPaintKey, TextPaint>,
    key: MemoSpanPaintKey,
    baseStyle: TextStyle,
    basePaint: TextPaint,
    customTypeface: Typeface?,
    typefaceResolver: MemoSpanTypefaceResolver,
): TextPaint = paintCache.getOrPut(key) {
    TextPaint(basePaint).also { paint ->
        paint.textSize = key.fontSizePx
        paint.typeface =
            baseStyle.resolveMemoTypeface(
                SpanStyle(
                    fontFamily = key.fontFamily,
                    fontWeight = key.fontWeight,
                    fontStyle = key.fontStyle,
                ),
                customTypeface = customTypeface,
                typefaceResolver = typefaceResolver,
            )
    }
}

private fun TextStyle.toBasePaintKey(density: Density, fallbackSizePx: Float): MemoSpanPaintKey = MemoSpanPaintKey(
    fontFamily = fontFamily,
    fontWeight = fontWeight ?: FontWeight.Normal,
    fontStyle = fontStyle ?: FontStyle.Normal,
    fontSizePx = if (fontSize == TextUnit.Unspecified) fallbackSizePx else resolveFontSizePx(density),
)

internal fun forEachMetricSpanSegment(
    annotatedText: AnnotatedString,
    onSegment: (
        start: Int,
        end: Int,
        fontFamily: FontFamily?,
        fontWeight: FontWeight?,
        fontStyle: FontStyle?,
        fontSize: TextUnit,
    ) -> Unit,
) {
    val metricSpans = collectMetricSpans(annotatedText)
    if (metricSpans.isEmpty()) return

    val byStart = metricSpans.sortedWith(compareBy<IndexedMetricSpan> { it.start }.thenBy { it.order })
    val byEnd = metricSpans.sortedWith(compareBy<IndexedMetricSpan> { it.end }.thenBy { it.order })
    val active = ActiveMetricStacks()
    var startIndex = 0
    var endIndex = 0
    var previousOffset = 0

    while (startIndex < byStart.size || endIndex < byEnd.size) {
        val nextStart = byStart.getOrNull(startIndex)?.start ?: Int.MAX_VALUE
        val nextEnd = byEnd.getOrNull(endIndex)?.end ?: Int.MAX_VALUE
        val offset = minOf(nextStart, nextEnd)
        if (active.isNotEmpty() && previousOffset < offset) {
            onSegment(
                previousOffset,
                offset,
                active.fontFamily.lastEntry()?.value,
                active.fontWeight.lastEntry()?.value,
                active.fontStyle.lastEntry()?.value,
                active.fontSize.lastEntry()?.value ?: TextUnit.Unspecified,
            )
        }
        while (endIndex < byEnd.size && byEnd[endIndex].end == offset) {
            active.remove(byEnd[endIndex])
            endIndex++
        }
        while (startIndex < byStart.size && byStart[startIndex].start == offset) {
            active.add(byStart[startIndex])
            startIndex++
        }
        previousOffset = offset
    }
}

private class ActiveMetricStacks {
    val fontFamily = TreeMap<Int, FontFamily>()
    val fontWeight = TreeMap<Int, FontWeight>()
    val fontStyle = TreeMap<Int, FontStyle>()
    val fontSize = TreeMap<Int, TextUnit>()

    fun isNotEmpty(): Boolean =
        fontFamily.isNotEmpty() || fontWeight.isNotEmpty() || fontStyle.isNotEmpty() || fontSize.isNotEmpty()

    fun add(span: IndexedMetricSpan) {
        span.style.fontFamily?.let { fontFamily[span.order] = it }
        span.style.fontWeight?.let { fontWeight[span.order] = it }
        span.style.fontStyle?.let { fontStyle[span.order] = it }
        if (span.style.fontSize != TextUnit.Unspecified) {
            fontSize[span.order] = span.style.fontSize
        }
    }

    fun remove(span: IndexedMetricSpan) {
        if (span.style.fontFamily != null) fontFamily.remove(span.order)
        if (span.style.fontWeight != null) fontWeight.remove(span.order)
        if (span.style.fontStyle != null) fontStyle.remove(span.order)
        if (span.style.fontSize != TextUnit.Unspecified) fontSize.remove(span.order)
    }
}

private fun collectMetricSpans(annotatedText: AnnotatedString): List<IndexedMetricSpan> {
    val maxOffset = annotatedText.length
    if (maxOffset == 0 || annotatedText.spanStyles.isEmpty()) return emptyList()
    val metricSpans = ArrayList<IndexedMetricSpan>(annotatedText.spanStyles.size)
    for ((index, range) in annotatedText.spanStyles.withIndex()) {
        val item = range.item
        val affectsMetrics =
            item.fontFamily != null ||
                item.fontWeight != null ||
                item.fontStyle != null ||
                item.fontSize != TextUnit.Unspecified
        if (!affectsMetrics) continue
        val start = range.start.coerceIn(0, maxOffset)
        val end = range.end.coerceIn(0, maxOffset)
        if (start < end) {
            metricSpans += IndexedMetricSpan(order = index, start = start, end = end, style = item)
        }
    }
    return metricSpans
}
