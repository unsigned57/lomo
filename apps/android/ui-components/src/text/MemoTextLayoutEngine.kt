package com.lomo.ui.text

import kotlin.math.ceil

internal interface MemoTextMeasurer {
    fun measureText(text: String, start: Int, end: Int): Float
}

internal data class MemoTextLayoutInput(
    val text: String,
    val maxWidthPx: Float,
    val fontSizePx: Float,
    val baseLetterSpacingPx: Float = 0f,
    val maxLines: Int = Int.MAX_VALUE,
    val lineHeightPx: Float = 0f,
    val baselinePx: Float = 0f,
    val protectedRanges: List<MemoTextProtectedRange> = emptyList(),
    val ellipsizeLastVisibleLine: Boolean = false,
)

internal data class MemoTextProtectedRange(val start: Int, val end: Int) {
    fun containsInteriorBoundary(boundaryOffset: Int): Boolean = boundaryOffset in (start + 1) until end
}

internal data class MemoTextLayout(val text: String, val lines: List<MemoTextLine>, val heightPx: Float) {
    val isEmpty: Boolean
        get() = lines.isEmpty()
}

internal data class MemoTextLine(
    val runs: List<MemoTextRun>,
    val ellipsis: MemoTextEllipsis?,
    val visualWidthPx: Float,
    val topPx: Float,
    val baselinePx: Float,
    val bottomPx: Float,
)

internal data class MemoTextEllipsis(val xPx: Float, val widthPx: Float)

internal data class MemoTextRun(val start: Int, val end: Int, val xPx: Float, val kind: MemoTextRunKind)

internal enum class MemoTextRunKind {
    Cjk,
    Latin,
    Whitespace,
    Punctuation,
    Other,
}

internal enum class MemoTextExpansionSlotKind {
    CjkCharacter,
    Space,
    CjkLatinBoundary,
}

internal class MemoTextLayoutEngine(private val measurer: MemoTextMeasurer) {
    fun layout(input: MemoTextLayoutInput): MemoTextLayout {
        if (input.text.isEmpty() || input.maxWidthPx <= 0f || input.maxLines <= 0) {
            return MemoTextLayout(text = input.text, lines = emptyList(), heightPx = 0f)
        }

        val tokens = tokenize(input.text, input.baseLetterSpacingPx)
        if (tokens.isEmpty()) {
            return MemoTextLayout(text = input.text, lines = emptyList(), heightPx = 0f)
        }

        val naturalLines = buildNaturalLines(tokens, input)
        val shouldJustifyParagraph = input.text.isCjkDominant()
        val lineHeight = input.lineHeightPx.coerceAtLeast(0f)
        val baselineOffset = input.baselinePx.coerceAtLeast(0f)
        val visibleLines = naturalLines.take(input.maxLines)
        val positioned =
            visibleLines
                .mapIndexed { index, line ->
                    val isTruncatedFinalLine =
                        input.ellipsizeLastVisibleLine &&
                            index == visibleLines.lastIndex &&
                            naturalLines.size > visibleLines.size
                    val isLastVisibleLine = index == naturalLines.lastIndex || index == input.maxLines - 1
                    line
                        .maybeEllipsized(input = input, shouldEllipsize = isTruncatedFinalLine)
                        .toPositionedLine(
                            input = input,
                            topPx = index * lineHeight,
                            baselinePx = index * lineHeight + baselineOffset,
                            bottomPx = (index + 1) * lineHeight,
                            shouldJustify =
                            shouldJustifyParagraph &&
                                !isTruncatedFinalLine &&
                                !isLastVisibleLine &&
                                !line.endsWithHardBreak,
                        )
                }
        val height =
            if (positioned.isEmpty()) {
                0f
            } else if (lineHeight > 0f) {
                lineHeight * positioned.size
            } else {
                positioned.size.toFloat()
            }
        return MemoTextLayout(
            text = input.text,
            lines = positioned,
            heightPx = ceil(height),
        )
    }

    private fun tokenize(text: String, baseLetterSpacingPx: Float): List<LayoutToken> {
        val tokens = mutableListOf<LayoutToken>()
        var index = 0
        while (index < text.length) {
            val codePoint = Character.codePointAt(text, index)
            val charCount = Character.charCount(codePoint)
            when {
                codePoint == NEWLINE_CODE_POINT -> {
                    tokens +=
                        LayoutToken(
                            source = text,
                            start = index,
                            end = index + charCount,
                            kind = MemoTextRunKind.Whitespace,
                            widthPx = 0f,
                            hardBreak = true,
                        )
                    index += charCount
                }

                Character.isWhitespace(codePoint) -> {
                    val start = index
                    index += charCount
                    while (index < text.length) {
                        val next = Character.codePointAt(text, index)
                        if (next == NEWLINE_CODE_POINT || !Character.isWhitespace(next)) break
                        index += Character.charCount(next)
                    }
                    tokens += createToken(text, start, index, MemoTextRunKind.Whitespace, baseLetterSpacingPx)
                }

                codePoint.isCjkLayoutCodePoint() -> {
                    tokens += createToken(text, index, index + charCount, MemoTextRunKind.Cjk, baseLetterSpacingPx)
                    index += charCount
                }

                codePoint.isMemoLayoutPunctuation() -> {
                    tokens +=
                        createToken(
                            text = text,
                            start = index,
                            end = index + charCount,
                            kind = MemoTextRunKind.Punctuation,
                            baseLetterSpacingPx = baseLetterSpacingPx,
                        )
                    index += charCount
                }

                codePoint.isLatinMemoTextCodePoint() -> {
                    val start = index
                    index += charCount
                    while (index < text.length) {
                        val next = Character.codePointAt(text, index)
                        if (!next.isLatinMemoTextCodePoint()) break
                        index += Character.charCount(next)
                    }
                    tokens += createToken(text, start, index, MemoTextRunKind.Latin, baseLetterSpacingPx)
                }

                else -> {
                    tokens += createToken(text, index, index + charCount, MemoTextRunKind.Other, baseLetterSpacingPx)
                    index += charCount
                }
            }
        }
        return tokens
    }

    private fun createToken(
        text: String,
        start: Int,
        end: Int,
        kind: MemoTextRunKind,
        baseLetterSpacingPx: Float,
    ): LayoutToken {
        val graphemeCount = text.codePointCount(start, end)
        val spacing = (graphemeCount - 1).coerceAtLeast(0) * baseLetterSpacingPx
        return LayoutToken(
            source = text,
            start = start,
            end = end,
            kind = kind,
            widthPx = measurer.measureText(text, start, end) + spacing,
            hardBreak = false,
        )
    }

    private fun buildNaturalLines(tokens: List<LayoutToken>, input: MemoTextLayoutInput): List<NaturalLine> {
        val lines = mutableListOf<NaturalLine>()
        val current = mutableListOf<LayoutToken>()
        var currentWidth = 0f
        var index = 0

        fun flush(hardBreak: Boolean) {
            trimTrailingWhitespace(current)
            if (current.isNotEmpty() || hardBreak) {
                lines +=
                    NaturalLine(
                        tokens = current.toList(),
                        endsWithHardBreak = hardBreak,
                    )
            }
            current.clear()
            currentWidth = 0f
        }

        while (index < tokens.size) {
            val token = tokens[index]
            val tokenFitsEmptyLine = token.widthPx <= input.maxWidthPx
            val candidateWidth = currentWidth + token.widthWithLeadingBoundary(current, input.baseLetterSpacingPx)
            when {
                token.hardBreak -> flush(hardBreak = true)

                current.isEmpty() && !tokenFitsEmptyLine -> {
                    val forced = splitOversizedToken(token, input)
                    lines += forced.lines
                    forced.remainder?.let { remainder ->
                        current += remainder
                        currentWidth = remainder.widthPx
                    }
                }

                current.isEmpty() || candidateWidth <= input.maxWidthPx -> {
                    current += token
                    currentWidth = candidateWidth
                }

                else -> {
                    // Keep closing marks with their preceding glyph and opening marks with
                    // the following text. The canvas cannot draw past its measured right edge.
                    val split = current.lastLegalBreakBefore(token)
                    val carry = if (split == 0) emptyList() else current.drop(split)
                    if (carry.isNotEmpty()) current.subList(split, current.size).clear()
                    flush(hardBreak = false)
                    for (moved in carry) {
                        currentWidth += moved.widthWithLeadingBoundary(current, input.baseLetterSpacingPx)
                        current += moved
                    }
                    // Retry on the shorter line. An indivisible cluster wider than the entire
                    // column uses a forced break, keeping all source offsets and making progress.
                    if (!token.isWhitespace) continue
                }
            }
            index += 1
        }

        flush(hardBreak = false)
        return lines
    }

    private fun splitOversizedToken(token: LayoutToken, input: MemoTextLayoutInput): ForcedSplitResult {
        val lines = mutableListOf<NaturalLine>()
        val current = mutableListOf<LayoutToken>()
        var currentWidth = 0f
        var index = token.start
        while (index < token.end) {
            val codePoint = Character.codePointAt(input.text, index)
            val next = index + Character.charCount(codePoint)
            val piece = createToken(input.text, index, next, token.kind, input.baseLetterSpacingPx)
            val candidateWidth = currentWidth + piece.widthWithLeadingBoundary(current, input.baseLetterSpacingPx)
            if (current.isNotEmpty() && candidateWidth > input.maxWidthPx) {
                lines += NaturalLine(tokens = current.toList(), endsWithHardBreak = false)
                current.clear()
                currentWidth = 0f
            }
            currentWidth += piece.widthWithLeadingBoundary(current, input.baseLetterSpacingPx)
            current += piece
            index = next
        }
        return ForcedSplitResult(lines = lines, remainder = current.singleOrWhole())
    }

    private fun NaturalLine.toPositionedLine(
        input: MemoTextLayoutInput,
        topPx: Float,
        baselinePx: Float,
        bottomPx: Float,
        shouldJustify: Boolean,
    ): MemoTextLine {
        val ellipsisWidth = input.ellipsisWidthPx.takeIf { hasEllipsis }
        val boundaries = if (ellipsisWidth == null) (tokens.size - 1).coerceAtLeast(0) else tokens.size
        val textWidth = tokens.sumOf { it.widthPx.toDouble() }.toFloat()
        val naturalWidth = textWidth + input.baseLetterSpacingPx * (tokens.size - 1).coerceAtLeast(0) +
            if (ellipsisWidth == null) 0f else ellipsisWidth + if (tokens.isEmpty()) 0f else input.baseLetterSpacingPx
        val slack = input.maxWidthPx - naturalWidth
        val slots = if (shouldJustify && slack > 0f) {
            expansionBoundaries(tokens, input.protectedRanges)
        } else {
            emptySet()
        }
        // Above 0.15em the line remains ragged.
        val stretch = if (slots.isEmpty()) 0f else slack / slots.size
        val justify = stretch > 0f && stretch <= input.fontSizePx * JUSTIFICATION_SLOT_EXPANSION_LIMIT_EM
        val runs = mutableListOf<MemoTextRun>()
        var x = 0f
        tokens.forEachIndexed { index, token ->
            val extraAfter = if (justify && index in slots) stretch else 0f
            val baseSpacingAfter = if (index < boundaries) input.baseLetterSpacingPx else 0f
            runs += MemoTextRun(token.start, token.end, x, token.kind)
            x += token.widthPx + baseSpacingAfter + extraAfter
        }
        return MemoTextLine(
            runs = runs,
            ellipsis = ellipsisWidth?.let { MemoTextEllipsis(x, it) },
            visualWidthPx = if (justify) input.maxWidthPx else naturalWidth,
            topPx = topPx,
            baselinePx = baselinePx,
            bottomPx = bottomPx,
        )
    }

    private fun NaturalLine.maybeEllipsized(input: MemoTextLayoutInput, shouldEllipsize: Boolean): NaturalLine =
        if (!shouldEllipsize) {
            this
        } else {
            copy(
                tokens = tokens.fitBeforeEllipsis(input),
                hasEllipsis = true,
            )
        }

    private fun List<LayoutToken>.fitBeforeEllipsis(input: MemoTextLayoutInput): List<LayoutToken> {
        val ellipsisWidth = input.ellipsisWidthPx
        if (ellipsisWidth > input.maxWidthPx) return emptyList()

        val fitted = mutableListOf<LayoutToken>()
        var width = 0f
        for (token in this) {
            val tokenWidth = token.widthWithLeadingBoundary(fitted, input.baseLetterSpacingPx)
            if (width + tokenWidth + input.baseLetterSpacingPx + ellipsisWidth > input.maxWidthPx) {
                fitTokenPiecesBeforeEllipsis(token, input, fitted, width, ellipsisWidth)
                break
            }
            fitted += token
            width += tokenWidth
        }
        return fitted
    }

    private fun fitTokenPiecesBeforeEllipsis(
        token: LayoutToken,
        input: MemoTextLayoutInput,
        fitted: MutableList<LayoutToken>,
        initialWidth: Float,
        ellipsisWidth: Float,
    ) {
        var width = initialWidth
        var index = token.start
        while (index < token.end) {
            val codePoint = Character.codePointAt(input.text, index)
            val next = index + Character.charCount(codePoint)
            val piece = createToken(input.text, index, next, token.kind, input.baseLetterSpacingPx)
            val pieceWidth = piece.widthWithLeadingBoundary(fitted, input.baseLetterSpacingPx)
            val widthWithEllipsis = width + pieceWidth + input.baseLetterSpacingPx + ellipsisWidth
            if (widthWithEllipsis > input.maxWidthPx) break
            fitted += piece
            width += pieceWidth
            index = next
        }
    }

    private val MemoTextLayoutInput.ellipsisWidthPx: Float
        get() = measurer.measureText(MEMO_TEXT_ELLIPSIS, 0, MEMO_TEXT_ELLIPSIS.length)

    private fun expansionBoundaries(
        tokens: List<LayoutToken>,
        protectedRanges: List<MemoTextProtectedRange>,
    ): Set<Int> {
        val selected = mutableSetOf<Int>()
        var preferred: MemoTextExpansionSlotKind? = null
        for (index in 0 until tokens.lastIndex) {
            val left = tokens[index]
            val kind = expansionKind(left, tokens[index + 1]) ?: continue
            if (protectedRanges.none { it.containsInteriorBoundary(left.end) }) {
                if (preferred == null || kind < preferred) {
                    preferred = kind
                    selected.clear()
                }
                if (kind == preferred) selected += index
            }
        }
        return selected
    }

    private companion object {
        private const val NEWLINE_CODE_POINT = '\n'.code
        private const val JUSTIFICATION_SLOT_EXPANSION_LIMIT_EM = 0.15f
    }
}
