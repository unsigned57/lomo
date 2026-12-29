package com.lomo.ui.text

import android.text.TextPaint
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.lomo.ui.component.card.MemoCardHeightCache
import com.lomo.ui.component.image.ImageLayoutRatios
import com.lomo.ui.util.SynchronizedLruStore
import kotlin.math.abs

private const val RUN_COALESCE_EPSILON_PX = 0.01f
private const val DRAW_PLAN_CACHE_MAX_ENTRIES = 256

internal class MemoDrawTextRun(val start: Int, val end: Int, val xPx: Float, val paint: TextPaint)

internal class MemoDrawEllipsis(val xPx: Float, val paint: TextPaint)

internal class MemoTextDrawPlan(
    val lineBackgroundRuns: List<List<GlyphBackgroundRun>>,
    val lineDrawRuns: List<List<MemoDrawTextRun>>,
    val ellipsisDraws: List<MemoDrawEllipsis?>,
)

internal data class MemoTextGlobalDrawPlanCacheKey(
    val layoutKey: MemoTextGlobalLayoutCacheKey,
    val spanStyles: List<AnnotatedString.Range<SpanStyle>>,
    val linkStyles: List<MemoUrlVisualStyle>,
    val baseStyle: TextStyle,
    val density: Float,
    val fontScale: Float,
    val customTypeface: android.graphics.Typeface?,
)

/** Releases process-wide typography and card measurements on memory pressure. */
fun clearMemoRenderingCaches() {
    MemoTextLayoutCache.clear()
    MemoTextDrawPlanCache.clear()
    MemoCardHeightCache.clear()
    ImageLayoutRatios.clear()
}

internal object MemoTextDrawPlanCache {
    private const val CHARS_PER_ENTRY = 512
    private const val RUNS_PER_ENTRY = 32
    private val store = SynchronizedLruStore<MemoTextGlobalDrawPlanCacheKey, MemoTextDrawPlan>(
        DRAW_PLAN_CACHE_MAX_ENTRIES,
    ) { key, plan ->
        1 + key.layoutKey.inputKey.text.length / CHARS_PER_ENTRY +
            (key.spanStyles.size + key.linkStyles.size + plan.lineDrawRuns.sumOf { it.size }) / RUNS_PER_ENTRY
    }

    fun get(key: MemoTextGlobalDrawPlanCacheKey): MemoTextDrawPlan? = store.get(key)

    fun put(key: MemoTextGlobalDrawPlanCacheKey, plan: MemoTextDrawPlan) {
        store.put(key, plan)
    }

    fun clear() {
        store.clear()
    }
}

internal fun buildMemoTextDrawPlan(
    annotatedText: AnnotatedString,
    layout: MemoTextLayout,
    measurer: MemoTextMeasurer,
    baseLetterSpacingPx: Float,
    linkStyles: List<MemoUrlVisualStyle>,
    paintContext: MemoGlyphPaintContext,
): MemoTextDrawPlan {
    val isPlain = annotatedText.spanStyles.isEmpty() && linkStyles.isEmpty()
    val backgrounds = ArrayList<List<GlyphBackgroundRun>>(layout.lines.size)
    val drawRuns = ArrayList<List<MemoDrawTextRun>>(layout.lines.size)
    val ellipsisDraws = ArrayList<MemoDrawEllipsis?>(layout.lines.size)
    val plainPaint = if (isPlain) paintContext.resolvePaint(0) else null
    val styleBreakpoints = if (isPlain) IntArray(0) else collectStyleBreakpoints(annotatedText, linkStyles)
    val styledContext = if (isPlain) {
        null
    } else {
        StyledLinePlanContext(
            annotatedText = annotatedText,
            measurer = measurer,
            baseLetterSpacingPx = baseLetterSpacingPx,
            styleBreakpoints = styleBreakpoints,
            paintContext = paintContext,
        )
    }
    for (line in layout.lines) {
        if (isPlain && plainPaint != null) {
            backgrounds.add(emptyList())
            drawRuns.add(buildPlainLineDrawRuns(line, plainPaint, baseLetterSpacingPx))
        } else if (styledContext != null) {
            val (lineBgs, lineDraws) = buildStyledLinePlan(line, styledContext)
            backgrounds.add(lineBgs)
            drawRuns.add(lineDraws)
        }
        ellipsisDraws.add(
            line.ellipsis?.let { ellipsis ->
                val paint = plainPaint ?: paintContext.resolvePaint(line.ellipsisStyleOffset())
                MemoDrawEllipsis(ellipsis.xPx, paint)
            },
        )
    }
    return MemoTextDrawPlan(
        lineBackgroundRuns = backgrounds,
        lineDrawRuns = drawRuns,
        ellipsisDraws = ellipsisDraws,
    )
}

private fun collectStyleBreakpoints(annotatedText: AnnotatedString, linkStyles: List<MemoUrlVisualStyle>): IntArray {
    val points = java.util.TreeSet<Int>()
    for (range in annotatedText.spanStyles) {
        points.add(range.start)
        points.add(range.end)
    }
    for (range in linkStyles) {
        points.add(range.start)
        points.add(range.end)
    }
    val out = IntArray(points.size)
    var index = 0
    for (point in points) {
        out[index++] = point
    }
    return out
}

private fun hasBreakpointInside(breakpoints: IntArray, start: Int, end: Int): Boolean {
    val position = breakpoints.binarySearch(start)
    val next = if (position >= 0) position + 1 else position.inv()
    return next < breakpoints.size && breakpoints[next] < end
}

private fun buildPlainLineDrawRuns(
    line: MemoTextLine,
    paint: TextPaint,
    baseLetterSpacingPx: Float,
): List<MemoDrawTextRun> {
    if (line.runs.isEmpty()) return emptyList()
    val merged = ArrayList<MemoDrawTextRun>(line.runs.size)
    var runStart = -1
    var runEnd = -1
    var runX = 0f
    var expectedEndX = 0f
    for (run in line.runs) {
        if (run.kind == MemoTextRunKind.Whitespace) continue
        val canMerge = runStart >= 0 &&
            run.start == runEnd &&
            abs(run.xPx - expectedEndX) <= RUN_COALESCE_EPSILON_PX
        if (canMerge) {
            runEnd = run.end
            expectedEndX = run.xPx + run.widthPx + baseLetterSpacingPx
        } else {
            if (runStart >= 0) merged += MemoDrawTextRun(runStart, runEnd, runX, paint)
            runStart = run.start
            runEnd = run.end
            runX = run.xPx
            expectedEndX = run.xPx + run.widthPx + baseLetterSpacingPx
        }
    }
    if (runStart >= 0) merged += MemoDrawTextRun(runStart, runEnd, runX, paint)
    return merged
}

private class StyledLinePlanContext(
    val annotatedText: AnnotatedString,
    val measurer: MemoTextMeasurer,
    val baseLetterSpacingPx: Float,
    val styleBreakpoints: IntArray,
    val paintContext: MemoGlyphPaintContext,
)

private fun buildStyledLinePlan(
    line: MemoTextLine,
    context: StyledLinePlanContext,
): Pair<List<GlyphBackgroundRun>, List<MemoDrawTextRun>> {
    val annotatedText = context.annotatedText
    val text = annotatedText.text
    val measurer = context.measurer
    val baseLetterSpacingPx = context.baseLetterSpacingPx
    val styleBreakpoints = context.styleBreakpoints
    val paintContext = context.paintContext
    val glyphBackgrounds = ArrayList<Pair<MemoTextGlyph, Color>>()
    val drawRuns = ArrayList<MemoDrawTextRun>()
    var runStart = -1
    var runEnd = -1
    var runX = 0f
    var expectedEndX = 0f
    var runPaint: TextPaint? = null

    fun emitSegment(start: Int, end: Int, xPx: Float, widthPx: Float, isWhitespace: Boolean, paint: TextPaint) {
        if (isWhitespace) return
        val canMerge = runPaint === paint &&
            start == runEnd &&
            abs(xPx - expectedEndX) <= RUN_COALESCE_EPSILON_PX
        if (canMerge) {
            runEnd = end
            expectedEndX = xPx + widthPx + baseLetterSpacingPx
        } else {
            val previousPaint = runPaint
            if (previousPaint != null) drawRuns += MemoDrawTextRun(runStart, runEnd, runX, previousPaint)
            runStart = start
            runEnd = end
            runX = xPx
            expectedEndX = xPx + widthPx + baseLetterSpacingPx
            runPaint = paint
        }
    }

    for (run in line.runs) {
        if (!hasBreakpointInside(styleBreakpoints, run.start, run.end)) {
            val bg = annotatedText.resolveBackgroundColor(run.start)
            val isWhitespace = run.kind == MemoTextRunKind.Whitespace
            if (bg != Color.Unspecified) {
                glyphBackgrounds += MemoTextGlyph(run.start, run.end, run.xPx, run.widthPx, isWhitespace) to bg
            }
            if (!isWhitespace) {
                emitSegment(
                    start = run.start,
                    end = run.end,
                    xPx = run.xPx,
                    widthPx = run.widthPx,
                    isWhitespace = false,
                    paint = paintContext.resolvePaint(run.start),
                )
            }
            continue
        }
        var x = run.xPx
        var index = run.start
        while (index < run.end) {
            val codePoint = Character.codePointAt(text, index)
            val next = index + Character.charCount(codePoint)
            val width = measurer.measureText(text, index, next)
            val isWhitespace = Character.isWhitespace(codePoint)
            val bg = annotatedText.resolveBackgroundColor(index)
            if (bg != Color.Unspecified) {
                glyphBackgrounds += MemoTextGlyph(index, next, x, width, isWhitespace) to bg
            }
            if (!isWhitespace) {
                emitSegment(
                    start = index,
                    end = next,
                    xPx = x,
                    widthPx = width,
                    isWhitespace = false,
                    paint = paintContext.resolvePaint(index),
                )
            }
            x += width
            if (next < run.end) x += baseLetterSpacingPx
            index = next
        }
    }
    runPaint?.let { paint ->
        drawRuns += MemoDrawTextRun(runStart, runEnd, runX, paint)
    }
    return mergeGlyphBackgroundRuns(glyphBackgrounds) to drawRuns
}

internal fun DrawScope.drawMemoTextLayout(
    text: String,
    layout: MemoTextLayout,
    drawPlan: MemoTextDrawPlan,
    measurer: MemoTextMeasurer,
    baseLetterSpacingPx: Float,
    selectionState: MemoTextSelectionState,
    selectionHighlightColor: Color,
) {
    val selectedRange = selectionState.selectedRange
    val highlightCornerRadius = SEARCH_HIGHLIGHT_CORNER_RADIUS.toPx()
    val horizontalPadPx = BACKGROUND_PILL_HORIZONTAL_PAD.toPx()
    val verticalInsetPx = BACKGROUND_PILL_VERTICAL_INSET.toPx()

    for (lineIndex in layout.lines.indices) {
        val line = layout.lines[lineIndex]
        val bgRuns = drawPlan.lineBackgroundRuns[lineIndex]
        if (bgRuns.isNotEmpty()) {
            val rawHeight = line.bottomPx - line.topPx
            val effectiveInset = verticalInsetPx.coerceAtMost(rawHeight / 4f)
            val top = line.topPx + effectiveInset
            val height = (rawHeight - effectiveInset * 2f).coerceAtLeast(0f)
            for (index in bgRuns.indices) {
                val run = bgRuns[index]
                val left = (run.startXPx - horizontalPadPx).coerceAtLeast(0f)
                val right = (run.endXPx + horizontalPadPx).coerceAtMost(size.width)
                drawRoundRect(
                    color = run.color,
                    topLeft = Offset(left, top),
                    size = Size(width = (right - left).coerceAtLeast(0f), height = height),
                    cornerRadius = CornerRadius(highlightCornerRadius, highlightCornerRadius),
                )
            }
        }
        if (selectedRange != null) {
            drawSelectionHighlight(line, text, measurer, baseLetterSpacingPx, selectedRange, selectionHighlightColor)
        }
    }

    drawIntoCanvas { canvas ->
        val nativeCanvas = canvas.nativeCanvas
        for (lineIndex in layout.lines.indices) {
            val baselinePx = layout.lines[lineIndex].baselinePx
            val runs = drawPlan.lineDrawRuns[lineIndex]
            for (index in runs.indices) {
                val run = runs[index]
                nativeCanvas.drawText(text, run.start, run.end, run.xPx, baselinePx, run.paint)
            }
            drawPlan.ellipsisDraws[lineIndex]?.let { ellipsis ->
                nativeCanvas.drawText(MEMO_TEXT_ELLIPSIS, ellipsis.xPx, baselinePx, ellipsis.paint)
            }
        }
    }
}

private fun DrawScope.drawSelectionHighlight(
    line: MemoTextLine,
    text: String,
    measurer: MemoTextMeasurer,
    baseLetterSpacingPx: Float,
    selectedRange: IntRange,
    selectionHighlightColor: Color,
) {
    var selectionMinX = Float.MAX_VALUE
    var selectionMaxX = Float.MIN_VALUE
    var hasSelection = false
    line.forEachGlyph(text, measurer, baseLetterSpacingPx) { glyph ->
        if (selectedRange.contains(glyph.start)) {
            hasSelection = true
            if (glyph.xPx < selectionMinX) selectionMinX = glyph.xPx
            val glyphMaxX = glyph.xPx + glyph.widthPx
            if (glyphMaxX > selectionMaxX) selectionMaxX = glyphMaxX
        }
    }
    if (hasSelection) {
        drawRect(
            color = selectionHighlightColor,
            topLeft = Offset(selectionMinX, line.topPx),
            size = Size(width = selectionMaxX - selectionMinX, height = line.bottomPx - line.topPx),
        )
    }
}

private fun MemoTextLine.ellipsisStyleOffset(): Int = runs
    .lastOrNull()
    ?.let { run -> (run.end - 1).coerceAtLeast(0) }
    ?: 0

/**
 * One contiguous background strip on a single line: glyphs that share a resolved background color
 * and are contiguous merge into one run so the renderer draws a single rounded rectangle instead
 * of per-glyph tiles.
 */
internal data class GlyphBackgroundRun(
    val startXPx: Float,
    val endXPx: Float,
    val color: Color,
    val startOffset: Int,
    val endOffset: Int,
)

internal fun mergeGlyphBackgroundRuns(glyphsWithColor: List<Pair<MemoTextGlyph, Color>>): List<GlyphBackgroundRun> {
    val runs = mutableListOf<GlyphBackgroundRun>()
    var currentColor: Color? = null
    var runStartX = 0f
    var runEndX = 0f
    var runStartOffset = 0
    var runEndOffset = 0
    glyphsWithColor.forEach { (glyph, color) ->
        if (currentColor == color && glyph.start == runEndOffset) {
            runEndX = glyph.xPx + glyph.widthPx
            runEndOffset = glyph.end
        } else {
            currentColor?.let { flushColor ->
                runs +=
                    GlyphBackgroundRun(
                        startXPx = runStartX,
                        endXPx = runEndX,
                        color = flushColor,
                        startOffset = runStartOffset,
                        endOffset = runEndOffset,
                    )
            }
            currentColor = color
            runStartX = glyph.xPx
            runEndX = glyph.xPx + glyph.widthPx
            runStartOffset = glyph.start
            runEndOffset = glyph.end
        }
    }
    currentColor?.let { flushColor ->
        runs +=
            GlyphBackgroundRun(
                startXPx = runStartX,
                endXPx = runEndX,
                color = flushColor,
                startOffset = runStartOffset,
                endOffset = runEndOffset,
            )
    }
    return runs
}

private val SEARCH_HIGHLIGHT_CORNER_RADIUS = 4.dp
private val BACKGROUND_PILL_HORIZONTAL_PAD = 1.5.dp
private val BACKGROUND_PILL_VERTICAL_INSET = 1.dp
