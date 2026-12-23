package com.lomo.ui.text

internal data class MemoDisplayTextState(
    var previousVisibleChar: Char? = null,
    var nextDoubleQuoteIsOpen: Boolean = true,
    var nextSingleQuoteIsOpen: Boolean = true,
    var chineseParenthesisDepth: Int = 0,
)

internal data class NormalizedChunk(val text: String, val nextIndex: Int)

internal fun appendNormalizedDisplayLiteral(builder: Appendable, source: CharSequence, state: MemoDisplayTextState) {
    var previousVisibleChar = state.previousVisibleChar
    var index = 0

    while (index < source.length) {
        val rawChar = source[index]
        previousVisibleChar =
            appendBoundaryIfNeeded(
                builder = builder,
                previousVisibleChar = previousVisibleChar,
                rawChar = rawChar,
            )

        val chunk =
            consumeSpecialChunk(
                source = source,
                index = index,
                previousVisibleChar = previousVisibleChar,
                state = state,
            ) ?: normalizeCharacterChunk(
                source = source,
                index = index,
                previousVisibleChar = previousVisibleChar,
                state = state,
            )

        builder.append(chunk.text)
        previousVisibleChar = chunk.text.last()
        index = chunk.nextIndex
    }

    state.previousVisibleChar = previousVisibleChar
}

private fun appendBoundaryIfNeeded(builder: Appendable, previousVisibleChar: Char?, rawChar: Char): Char? {
    if (
        !canInsertBoundarySpace(
            left = previousVisibleChar,
            right = rawChar,
        )
    ) {
        return previousVisibleChar
    }

    builder.append(' ')
    return ' '
}

private fun consumeSpecialChunk(
    source: CharSequence,
    index: Int,
    previousVisibleChar: Char?,
    state: MemoDisplayTextState,
): NormalizedChunk? = consumeDashRunChunk(
    source = source,
    index = index,
    previousVisibleChar = previousVisibleChar,
) ?: consumeRepeatedQuoteChunk(
    source = source,
    index = index,
    previousVisibleChar = previousVisibleChar,
    state = state,
)
