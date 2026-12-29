package com.lomo.app.feature.memo

import androidx.compose.ui.text.TextRange
import com.lomo.domain.model.markdown.MarkdownRenderBlock
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.model.markdown.MarkdownRenderInline
import com.lomo.ui.component.input.InputEditorLink
import com.lomo.ui.component.input.mergeInputHiddenRanges
import com.lomo.ui.component.markdown.MarkdownRenderState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal data class MemoEditorReminderChip(val label: String, val range: TextRange)

internal data class MemoEditorContentState(
    val sourceText: String,
    val renderState: MarkdownRenderState,
    val annotations: MemoEditorAnnotations = MemoEditorAnnotations(),
)

internal data class MemoEditorAnnotations(
    val reminders: ImmutableList<MemoEditorReminderChip> = persistentListOf(),
    val links: ImmutableList<InputEditorLink> = persistentListOf(),
) {
    val hiddenRanges: ImmutableList<TextRange> = if (reminders.isEmpty()) {
        persistentListOf()
    } else {
        mergeInputHiddenRanges(reminders.map { it.range })
    }
}

/** Convert parser spans once. Styling a Wiki label never rewrites the target or moves the caret. */
internal fun projectMemoEditorAnnotations(
    sourceText: String,
    document: MarkdownRenderDocument,
    dueAt: (String) -> LocalDateTime,
): MemoEditorAnnotations {
    val nodes = buildList { document.blocks.forEach { collectEditorNodes(it, this) } }
    if (nodes.isEmpty()) return MemoEditorAnnotations()
    val bytes = sourceText.encodeToByteArray()
    require(document.sourceByteLength == bytes.size.toULong()) { "Editor document must describe this source" }
    val reminders = mutableListOf<MemoEditorReminderChip>()
    val links = mutableListOf<InputEditorLink>()
    var previousByte = 0
    var previousCharacter = 0
    for (node in nodes.sortedBy { it.sourceSpan.startByte }) {
        val start = node.sourceSpan.startByte.toInt()
        val end = node.sourceSpan.endByte.toInt()
        require(start >= previousByte && end in start..bytes.size) { "Editor spans must be disjoint source ranges" }
        val characterStart = previousCharacter + bytes.decodeToString(previousByte, start, true).length
        val token = bytes.decodeToString(start, end, true)
        val characterEnd = characterStart + token.length
        previousByte = end
        previousCharacter = characterEnd
        when (node) {
            is MarkdownRenderInline.Reminder -> {
                require(token == node.token) { "Reminder span does not match its owner token" }
                reminders += MemoEditorReminderChip(
                    label = ReminderDateFormat.format(dueAt(token)),
                    range = reminderEditorRemovalRange(sourceText, characterStart, characterEnd),
                )
            }

            is MarkdownRenderInline.WikiReference -> {
                val range = TextRange(characterStart, characterEnd)
                val label = if (node.inlines.isEmpty()) {
                    range
                } else {
                    val from = node.inlines.first().sourceSpan.startByte.toInt()
                    val to = node.inlines.last().sourceSpan.endByte.toInt()
                    TextRange(
                        characterStart + bytes.decodeToString(start, from, true).length,
                        characterEnd - bytes.decodeToString(to, end, true).length,
                    )
                }
                links += InputEditorLink(range, label)
            }

            else -> error("Unexpected editor annotation")
        }
    }
    return MemoEditorAnnotations(reminders.toImmutableList(), links.toImmutableList())
}

private val ReminderDateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun reminderEditorRemovalRange(text: String, start: Int, end: Int): TextRange {
    val lineStart = text.lastIndexOf('\n', start - 1) + 1
    val nextBreak = text.indexOf('\n', end)
    val lineEnd = if (nextBreak < 0) text.length else nextBreak
    if (text.substring(lineStart, start).isBlank() && text.substring(end, lineEnd).isBlank()) {
        return if (nextBreak >= 0) {
            TextRange(lineStart, nextBreak + 1)
        } else {
            TextRange(if (lineStart > 0) lineStart - 1 else 0, lineEnd)
        }
    }
    return when {
        start > lineStart && text[start - 1] == ' ' -> TextRange(start - 1, end)
        start == lineStart && end < lineEnd && text[end] == ' ' -> TextRange(start, end + 1)
        else -> TextRange(start, end)
    }
}

private fun collectEditorNodes(block: MarkdownRenderBlock, result: MutableList<MarkdownRenderInline>) {
    when (block) {
        is MarkdownRenderBlock.Paragraph -> block.inlines.forEach { collectEditorNodes(it, result) }

        is MarkdownRenderBlock.Heading -> block.inlines.forEach { collectEditorNodes(it, result) }

        is MarkdownRenderBlock.BlockQuote -> block.blocks.forEach { collectEditorNodes(it, result) }

        is MarkdownRenderBlock.ListBlock -> block.items.forEach { item ->
            item.blocks.forEach { collectEditorNodes(it, result) }
        }

        is MarkdownRenderBlock.Table -> (block.header + block.rows.flatten()).forEach { cell ->
            cell.inlines.forEach { collectEditorNodes(it, result) }
        }

        else -> Unit
    }
}

private fun collectEditorNodes(inline: MarkdownRenderInline, result: MutableList<MarkdownRenderInline>) {
    when (inline) {
        is MarkdownRenderInline.Reminder -> result += inline
        is MarkdownRenderInline.Strong -> inline.inlines.forEach { collectEditorNodes(it, result) }
        is MarkdownRenderInline.Emphasis -> inline.inlines.forEach { collectEditorNodes(it, result) }
        is MarkdownRenderInline.Strikethrough -> inline.inlines.forEach { collectEditorNodes(it, result) }
        is MarkdownRenderInline.Underline -> inline.inlines.forEach { collectEditorNodes(it, result) }
        is MarkdownRenderInline.Highlight -> inline.inlines.forEach { collectEditorNodes(it, result) }
        is MarkdownRenderInline.Link -> inline.inlines.forEach { collectEditorNodes(it, result) }
        is MarkdownRenderInline.WikiReference -> result += inline
        else -> Unit
    }
}
