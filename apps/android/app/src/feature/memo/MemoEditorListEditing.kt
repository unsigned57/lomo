package com.lomo.app.feature.memo

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

private const val DRAFT_ORDERED_DELIMITER_GROUP = 5
private const val DRAFT_SPACING_GROUP = 6
private const val MAX_ORDERED_MARKER_NUMBER = 999_999_999L
private const val MAX_FENCE_INDENT = 3
private const val MIN_FENCE_LENGTH = 3

private val draftListMarker = Regex("""^([\t ]*)(?:([-*+])([\t ]+\[[ xX]])?|([0-9]{1,9})([.)]))([\t ]+)""")

/** A single draft transaction: continue/exit the item, renumber siblings, and move the caret.
 * This edits the input buffer only; preview and committed Markdown keep the Rust semantic owner.
 */
internal fun autoContinueListMarker(oldValue: TextFieldValue, newValue: TextFieldValue): TextFieldValue? {
    if (newValue.composition != null || !newValue.selection.collapsed) return null
    val oldText = oldValue.text
    val text = newValue.text
    val cursor = newValue.selection.start
    val insertion = cursor - 1
    if (text.length != oldText.length + 1 || insertion !in text.indices || text[insertion] != '\n') return null
    if (text.removeRange(insertion, cursor) != oldText) return null
    val lineStart = oldText.lastIndexOf('\n', insertion - 1) + 1
    if (insideDraftCodeFence(oldText, lineStart)) return null
    val line = oldText.substring(lineStart, insertion)
    val marker = draftListMarker.matchAt(line, 0) ?: return null
    if (line.substring(marker.value.length).isBlank()) {
        return TextFieldValue(text.removeRange(lineStart, insertion), TextRange(lineStart + 1))
    }
    val indent = marker.groupValues[1]
    val bullet = marker.groupValues[2]
    val checkbox = marker.groupValues[3]
    val number = marker.groupValues[4]
    val delimiter = marker.groupValues[DRAFT_ORDERED_DELIMITER_GROUP]
    val spacing = marker.groupValues[DRAFT_SPACING_GROUP]
    val nextNumber = if (number.isEmpty()) null else number.toLong() + 1L
    if (nextNumber != null && nextNumber > MAX_ORDERED_MARKER_NUMBER) return null
    val nextMarker = if (nextNumber != null) {
        "$indent$nextNumber$delimiter$spacing"
    } else {
        indent + bullet + (if (checkbox.isEmpty()) "" else " [ ]") + spacing
    }
    val suffix = if (nextNumber == null) "" else renumberDraftSiblings(text, cursor, indent, delimiter, nextNumber)
    val updatedText = if (nextNumber == null) {
        buildString(text.length + nextMarker.length) {
            append(text, 0, cursor)
            append(nextMarker)
            append(text, cursor, text.length)
        }
    } else {
        text.substring(0, cursor) + nextMarker + suffix
    }
    return TextFieldValue(updatedText, TextRange(cursor + nextMarker.length))
}

private data class DraftFenceLine(val marker: Char, val length: Int, val infoStart: Int, val lineEnd: Int)

private fun parseDraftFenceLine(text: CharSequence, lineStart: Int, lineEnd: Int): DraftFenceLine? {
    var pos = lineStart
    var spaces = 0
    while (pos < lineEnd && text[pos] == ' ' && spaces <= MAX_FENCE_INDENT) {
        spaces += 1
        pos += 1
    }
    if (spaces > MAX_FENCE_INDENT || pos >= lineEnd) return null
    val ch = text[pos]
    if (ch != '`' && ch != '~') return null
    var fenceEnd = pos
    while (fenceEnd < lineEnd && text[fenceEnd] == ch) {
        fenceEnd += 1
    }
    val fenceLen = fenceEnd - pos
    return if (fenceLen >= MIN_FENCE_LENGTH) DraftFenceLine(ch, fenceLen, fenceEnd, lineEnd) else null
}

private fun updateDraftFenceState(
    text: CharSequence,
    fence: DraftFenceLine,
    openingChar: Char,
    openingLen: Int,
): Pair<Char, Int> {
    if (openingLen == 0) {
        val validBacktick = fence.marker != '`' ||
            (fence.infoStart until fence.lineEnd).none { text[it] == '`' }
        return if (validBacktick) fence.marker to fence.length else openingChar to openingLen
    }
    val isClosing = fence.marker == openingChar &&
        fence.length >= openingLen &&
        (fence.infoStart until fence.lineEnd).all { text[it].isWhitespace() }
    return if (isClosing) '\u0000' to 0 else openingChar to openingLen
}

private fun insideDraftCodeFence(text: CharSequence, endExclusive: Int): Boolean {
    var openingChar = '\u0000'
    var openingLen = 0
    var lineStart = 0
    while (lineStart < endExclusive) {
        var lineEnd = lineStart
        while (lineEnd < endExclusive && text[lineEnd] != '\n') {
            lineEnd += 1
        }
        val fence = parseDraftFenceLine(text, lineStart, lineEnd)
        if (fence != null) {
            val next = updateDraftFenceState(text, fence, openingChar, openingLen)
            openingChar = next.first
            openingLen = next.second
        }
        lineStart = lineEnd + 1
    }
    return openingLen > 0
}

private fun renumberDraftSiblings(
    fullText: String,
    startOffset: Int,
    indent: String,
    delimiter: String,
    insertedNumber: Long,
): String {
    var number = insertedNumber
    val out = StringBuilder(fullText.length - startOffset + 16)
    var pos = startOffset
    var firstFragment = true
    var stopped = false
    while (pos <= fullText.length && !stopped) {
        val nextNewline = fullText.indexOf('\n', pos)
        val lineEnd = if (nextNewline < 0) fullText.length else nextNewline
        if (firstFragment) {
            out.append(fullText, pos, lineEnd)
            firstFragment = false
        } else {
            val line = fullText.substring(pos, lineEnd)
            val appended = appendRenumberedSiblingLine(out, line, indent, delimiter, number)
            if (appended == null) {
                // Stop scanning as soon as the ordered sibling run ends.
                out.append(fullText, pos, fullText.length)
                stopped = true
            } else {
                number = appended
            }
        }
        if (!stopped) {
            if (nextNewline < 0) {
                stopped = true
            } else {
                out.append('\n')
                pos = nextNewline + 1
            }
        }
    }
    return out.toString()
}

private fun appendRenumberedSiblingLine(
    out: StringBuilder,
    line: String,
    indent: String,
    delimiter: String,
    currentNumber: Long,
): Long? {
    if (line.isBlank()) {
        out.append(line)
        return currentNumber
    }
    val leadingLen = line.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) line.length else it }
    if (leadingLen > indent.length) {
        out.append(line)
        return currentNumber
    }
    val marker = draftListMarker.matchAt(line, 0)
    if (marker == null ||
        marker.groupValues[1] != indent ||
        marker.groupValues[DRAFT_ORDERED_DELIMITER_GROUP] != delimiter
    ) {
        return null
    }
    val nextNumber = currentNumber + 1L
    val digits = marker.groups[4] ?: error("Ordered draft marker has no number")
    out.append(line, 0, digits.range.first)
    out.append(nextNumber)
    out.append(line, digits.range.last + 1, line.length)
    return nextNumber
}
