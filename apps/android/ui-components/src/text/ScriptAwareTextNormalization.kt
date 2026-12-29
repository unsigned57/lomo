package com.lomo.ui.text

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

        val specialNextIndex =
            appendSpecialChunk(
                builder = builder,
                source = source,
                index = index,
                previousVisibleChar = previousVisibleChar,
                state = state,
            )
        if (specialNextIndex >= 0) {
            previousVisibleChar = state.previousVisibleChar
            index = specialNextIndex
        } else {
            val normalizedChar =
                normalizeCharacter(
                    source = source,
                    index = index,
                    previousVisibleChar = previousVisibleChar,
                    state = state,
                )
            builder.append(normalizedChar)
            previousVisibleChar = normalizedChar
            index += 1
        }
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

private fun appendSpecialChunk(
    builder: Appendable,
    source: CharSequence,
    index: Int,
    previousVisibleChar: Char?,
    state: MemoDisplayTextState,
): Int {
    val dashNext =
        tryAppendDashRun(
            builder = builder,
            source = source,
            index = index,
            previousVisibleChar = previousVisibleChar,
            state = state,
        )
    if (dashNext >= 0) {
        return dashNext
    }
    return tryAppendRepeatedQuote(
        builder = builder,
        source = source,
        index = index,
        previousVisibleChar = previousVisibleChar,
        state = state,
    )
}
