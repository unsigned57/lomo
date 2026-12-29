package com.lomo.ui.component.input

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

data class InputEditorLink(val range: TextRange, val label: TextRange) {
    init {
        require(!range.reversed && !label.reversed && label.start >= range.start && label.end <= range.end)
    }
}

@Composable
internal fun rememberInputEditorHiddenText(
    sourceText: String,
    ranges: List<TextRange>,
    links: List<InputEditorLink>,
): InputEditorHiddenText {
    val currentSource = rememberUpdatedState(sourceText)
    val currentRanges = rememberUpdatedState(ranges)
    val currentLinks = rememberUpdatedState(links)
    val colors = MaterialTheme.colorScheme
    val address = rememberUpdatedState(SpanStyle(color = InputSheetTokens.linkAddressColor(colors)))
    val alias = rememberUpdatedState(SpanStyle(color = colors.primary, fontWeight = FontWeight.Medium))
    // BasicTextField keys its transformed state and IME session on this object's identity.
    // Observe changing projection inputs without replacing the active session on every keystroke.
    return remember { InputEditorHiddenText(currentSource, currentRanges, currentLinks, address, alias) }
}

/** Output-only annotations. Compose owns cursor, selection and IME offset mapping. */
internal class InputEditorHiddenText(
    private val sourceText: State<String>,
    private val ranges: State<List<TextRange>>,
    private val links: State<List<InputEditorLink>>,
    private val address: State<SpanStyle>,
    private val alias: State<SpanStyle>,
) : OutputTransformation {
    override fun TextFieldBuffer.transformOutput() {
        val hiddenRanges = ranges.value
        val linkList = links.value
        if (hiddenRanges.isEmpty() && linkList.isEmpty()) return
        // A newer input snapshot stays raw until its owner render projection arrives.
        val source = sourceText.value
        if (!source.contentEquals(asCharSequence())) return
        validateHiddenRanges(source, hiddenRanges)
        hiddenRanges.asReversed().forEach { replace(it.start, it.end, "") }
        var removed = 0
        var index = 0
        for ((range, label) in linkList) {
            while (index < hiddenRanges.size && hiddenRanges[index].end <= range.start) {
                removed += hiddenRanges[index++].length
            }
            require(index == hiddenRanges.size || hiddenRanges[index].start >= range.end) {
                "Links cannot overlap hidden metadata"
            }
            addStyle(address.value, range.start - removed, range.end - removed)
            addStyle(alias.value, label.start - removed, label.end - removed)
        }
    }
}

fun inputEditorVisibleText(sourceText: String, ranges: List<TextRange>): String {
    validateHiddenRanges(sourceText, ranges)
    return buildString {
        var previousEnd = 0
        ranges.forEach { range ->
            append(sourceText, previousEnd, range.start)
            previousEnd = range.end
        }
        append(sourceText, previousEnd, sourceText.length)
    }
}

/** Backspace, selection replacement and IME edits cannot leave half a hidden token behind. */
fun applyInputHiddenTextEdit(
    previous: TextFieldValue,
    proposed: TextFieldValue,
    ranges: List<TextRange>,
): TextFieldValue {
    validateHiddenRanges(previous.text, ranges)
    if (previous.text == proposed.text) return proposed
    val prefix = previous.text.commonPrefixWith(proposed.text).length
    val suffix = previous.text.substring(prefix).commonSuffixWith(proposed.text.substring(prefix)).length
    val oldEnd = previous.text.length - suffix
    val affected = ranges.filter { it.start < oldEnd && it.end > prefix }
    if (affected.isEmpty()) {
        val inserted = proposed.text.substring(prefix, proposed.text.length - suffix)
        val afterAtom = ranges.any { it.end == prefix }
        if (afterAtom && !previous.text[prefix - 1].isWhitespace() &&
            inserted.isNotEmpty() && !inserted.first().isWhitespace()
        ) {
            fun shifted(offset: Int): Int = if (offset >= prefix) offset + 1 else offset
            return TextFieldValue(
                proposed.text.replaceRange(prefix, prefix, " "),
                TextRange(shifted(proposed.selection.start), shifted(proposed.selection.end)),
                proposed.composition?.let { TextRange(shifted(it.start), shifted(it.end)) },
            )
        }
        return proposed
    }
    val start = minOf(prefix, affected.first().start)
    val end = maxOf(oldEnd, affected.last().end)
    val inserted = proposed.text.substring(prefix, proposed.text.length - suffix)
    val text = previous.text.replaceRange(start, end, inserted)
    return TextFieldValue(text, TextRange(start + inserted.length))
}

fun removeInputTextRange(value: TextFieldValue, sourceText: String, range: TextRange): TextFieldValue {
    require(value.text == sourceText) { "Text removal requires the current editor snapshot" }
    validateHiddenRanges(sourceText, listOf(range))
    fun offset(position: Int): Int = when {
        position <= range.start -> position
        position <= range.end -> range.start
        else -> position - range.length
    }
    return TextFieldValue(
        text = sourceText.removeRange(range.start, range.end),
        selection = TextRange(offset(value.selection.start), offset(value.selection.end)),
    )
}

/** Coalesces adjacent hidden metadata lines while each badge retains its exact cancellation range. */
fun mergeInputHiddenRanges(ranges: List<TextRange>): ImmutableList<TextRange> {
    val merged = mutableListOf<TextRange>()
    ranges.sortedBy { it.start }.forEach { range ->
        require(!range.reversed && !range.collapsed && range.start >= 0)
        val previous = merged.lastOrNull()
        if (previous != null && range.start <= previous.end) {
            merged[merged.lastIndex] = TextRange(previous.start, maxOf(previous.end, range.end))
        } else {
            merged += range
        }
    }
    return merged.toImmutableList()
}

private fun validateHiddenRanges(text: String, ranges: List<TextRange>) {
    var previousEnd = 0
    ranges.forEach { range ->
        require(!range.reversed && !range.collapsed && range.start >= previousEnd && range.end <= text.length) {
            "Hidden text ranges must be ordered, disjoint and inside the source"
        }
        previousEnd = range.end
    }
}
