package com.lomo.ui.text

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration

class MemoTextActions(val open: (String) -> Unit, val quote: (String) -> Unit, val quoteLabel: String)

val LocalMemoTextActions = androidx.compose.runtime.staticCompositionLocalOf<MemoTextActions?> { null }

internal fun AnnotatedString.withSearchHighlight(query: String, highlightColor: Color): AnnotatedString {
    if (query.isBlank() || isEmpty()) return this

    // Match against the original UTF-16 indices. Lowercasing can expand a character
    // (for example İ), shifting a later match outside the source annotation bounds.
    var found = text.indexOf(query, ignoreCase = true)
    if (found < 0) return this
    val style = SpanStyle(background = highlightColor)
    val editable = AnnotatedString.Builder()
    editable.append(this)
    while (found >= 0) {
        val end = found + query.length
        editable.addStyle(style, found, end)
        found = text.indexOf(query, startIndex = end, ignoreCase = true)
    }
    return editable.toAnnotatedString()
}

internal fun AnnotatedString.resolveSpanStyle(offset: Int): SpanStyle {
    var merged = SpanStyle()
    var hasMatch = false
    for (range in spanStyles) {
        if (offset in range.start until range.end) {
            val next = range.item
            merged =
                if (!hasMatch) {
                    hasMatch = true
                    next
                } else {
                    merged.merge(next).copy(
                        textDecoration = combineTextDecorations(merged.textDecoration, next.textDecoration),
                    )
                }
        }
    }
    return merged
}

private fun combineTextDecorations(base: TextDecoration?, overlay: TextDecoration?): TextDecoration? = when {
    base == null -> overlay
    overlay == null -> base
    base == overlay -> base
    else -> TextDecoration.combine(listOf(base, overlay))
}

internal fun AnnotatedString.resolveBackgroundColor(offset: Int): Color = spanStyles
    .lastOrNull { range ->
        offset in range.start until range.end && range.item.background != Color.Unspecified
    }
    ?.run {
        item.background
    }
    ?: Color.Unspecified
