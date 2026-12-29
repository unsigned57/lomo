package com.lomo.ui.text

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.style.TextDecoration

/** Immutable paint inputs only. The URL and interaction listener stay in the composition. */
internal data class MemoUrlVisualStyle(val start: Int, val end: Int, val color: Color, val isUnderlineText: Boolean)

internal fun AnnotatedString.linkVisualStyles(
    links: List<AnnotatedString.Range<LinkAnnotation>>,
    defaultColor: Color,
): List<MemoUrlVisualStyle> {
    if (links.isEmpty()) return emptyList()
    val spans = spanStyles
    return links.map { link ->
        val start = link.start
        val end = link.end
        val annotation = links.lastOrNull { it.start < end && it.end > start }?.item
        val style = (annotation as? LinkAnnotation.Url)?.styles?.style
        var color = defaultColor
        var underline = false
        for (span in spans) {
            if (span.start >= end || span.end <= start) continue
            if (span.item.color != Color.Unspecified) color = span.item.color
            span.item.textDecoration?.let { underline = it.contains(TextDecoration.Underline) }
        }
        if (style != null) {
            if (style.color != Color.Unspecified) color = style.color
            underline = style.textDecoration?.contains(TextDecoration.Underline) == true
        }
        MemoUrlVisualStyle(start, end, color, underline)
    }
}
