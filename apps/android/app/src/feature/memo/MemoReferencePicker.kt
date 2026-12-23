package com.lomo.app.feature.memo

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.markdown.MarkdownRenderBlock
import com.lomo.domain.model.markdown.MarkdownRenderInline
import com.lomo.domain.repository.MemoReferenceRepository
import com.lomo.domain.repository.MemoReferenceRequest
import com.lomo.ui.component.input.InputEditorDisplayMode
import com.lomo.ui.component.input.InputSheetPicker
import com.lomo.ui.component.markdown.MarkdownRenderState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private const val MAX_REFERENCE_TRIGGER_LENGTH = 65

internal enum class ReferenceInsertMode {
    Link,
    Quote,
}

internal data class ReferenceTrigger(val range: TextRange, val query: String)

internal data class ReferenceSearchCandidate(val memo: Memo, val previewText: String, val tags: ImmutableList<String>)

internal fun referenceTrigger(value: TextFieldValue): ReferenceTrigger? {
    if (!value.selection.collapsed) return null
    val end = value.selection.end
    val text = value.text
    val windowStart = (end - MAX_REFERENCE_TRIGGER_LENGTH).coerceAtLeast(0)
    val window = text.substring(windowStart, end)
    val wiki = window.lastIndexOf("[[")
    val at = window.lastIndexOf('@')
    return when {
        wiki > at -> text.wikiTrigger(windowStart + wiki, end)
        at >= 0 -> text.mentionTrigger(windowStart + at, end)
        else -> null
    }
}

private fun String.wikiTrigger(start: Int, end: Int): ReferenceTrigger? {
    if (start > 0 && this[start - 1] in "!\\[") return null
    val query = substring(start + 2, end)
    if (query.any { it.isISOControl() || it in "[]|#<>" }) return null
    val close = if (startsWith("]]", end)) end + 2 else end
    return ReferenceTrigger(TextRange(start, close), query)
}

private fun String.mentionTrigger(start: Int, end: Int): ReferenceTrigger? {
    if (start > 0) {
        val before = this[start - 1]
        if (before in 'a'..'z' || before in 'A'..'Z' || before.isDigit() || before in "._+-@\\/") return null
    }
    val query = substring(start + 1, end)
    if (query.firstOrNull()?.isDigit() == true || query.any { it.isWhitespace() || it in "，。！？,!?;；()[]<>/" }) {
        return null
    }
    return ReferenceTrigger(TextRange(start, end), query)
}

private fun MarkdownRenderInline.acceptsReferenceAt(byte: ULong): Boolean {
    if (byte !in sourceSpan.startByte until sourceSpan.endByte) return false
    return when (this) {
        is MarkdownRenderInline.Text -> true
        is MarkdownRenderInline.WikiReference -> byte == sourceSpan.startByte
        is MarkdownRenderInline.Emphasis -> inlines.any { it.acceptsReferenceAt(byte) }
        is MarkdownRenderInline.Strong -> inlines.any { it.acceptsReferenceAt(byte) }
        is MarkdownRenderInline.Strikethrough -> inlines.any { it.acceptsReferenceAt(byte) }
        is MarkdownRenderInline.Underline -> inlines.any { it.acceptsReferenceAt(byte) }
        is MarkdownRenderInline.Highlight -> inlines.any { it.acceptsReferenceAt(byte) }
        else -> false
    }
}

private fun MarkdownRenderBlock.hasTextAt(byte: ULong): Boolean {
    if (byte !in sourceSpan.startByte until sourceSpan.endByte) return false
    fun List<MarkdownRenderInline>.containsText() = any { it.acceptsReferenceAt(byte) }
    return when (this) {
        is MarkdownRenderBlock.Paragraph -> inlines.containsText()
        is MarkdownRenderBlock.Heading -> inlines.containsText()
        is MarkdownRenderBlock.BlockQuote -> blocks.any { it.hasTextAt(byte) }
        is MarkdownRenderBlock.ListBlock -> items.any { item -> item.blocks.any { it.hasTextAt(byte) } }
        is MarkdownRenderBlock.Table -> (header + rows.flatten()).any { it.inlines.containsText() }
        else -> false
    }
}

internal fun referenceInsertion(
    value: TextFieldValue,
    range: TextRange,
    markdown: String,
    quote: Boolean,
): TextFieldValue {
    val prefix = value.text.substring(0, range.min)
    val suffix = value.text.substring(range.max)
    val insert = if (quote) {
        val separator = when {
            prefix.isEmpty() || prefix.endsWith("\n\n") -> ""
            prefix.endsWith('\n') -> "\n"
            else -> "\n\n"
        }
        "$separator$markdown\n\n"
    } else {
        markdown
    }
    return TextFieldValue(prefix + insert + suffix, TextRange(prefix.length + insert.length))
}

internal fun removeReferenceTriggerRange(value: TextFieldValue, range: TextRange): TextFieldValue {
    val prefix = value.text.substring(0, range.min)
    val suffix = value.text.substring(range.max)
    return TextFieldValue(prefix + suffix, TextRange(prefix.length))
}

private fun MemoEditorContentState.acceptsTrigger(text: String, start: Int): Boolean {
    if (!sourceText.regionMatches(0, text, 0, start + 1)) return false
    val document = (renderState as? MarkdownRenderState.Ready)?.document ?: return false
    val byte = text.substring(0, start).encodeToByteArray().size.toULong()
    return document.blocks.any { it.hasTextAt(byte) }
}

private fun MemoEditorController.stillEditing(value: TextFieldValue): Boolean =
    inputValue.text == value.text && inputValue.selection == value.selection

private fun MemoEditorController.quoteCandidate(candidate: ReferenceSearchCandidate, anchor: ReferenceTrigger?) {
    if (anchor != null) updateInputValue(removeReferenceTriggerRange(inputValue, anchor.range))
    attachQuote(
        PendingMemoQuote(
            targetId = candidate.memo.id,
            timestamp = candidate.memo.displayTimestamp().replace('_', '-'),
            excerpt = candidate.previewText,
        ),
    )
}

@Composable
internal fun rememberMemoReferencePicker(
    controller: MemoEditorController,
    state: MemoEditorContentState,
    manual: Boolean,
    onExpand: () -> Unit,
    onClose: () -> Unit,
): InputSheetPicker? {
    if (controller.displayMode != InputEditorDisplayMode.Edit) return null
    val value = controller.inputValue
    val trigger = referenceTrigger(value)
    val triggerStart = trigger?.run { range.start }
    var dismissed by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(triggerStart) {
        if (trigger == null) dismissed = null
    }
    val anchor = trigger?.takeIf { candidate ->
        dismissed != candidate.range.start && state.acceptsTrigger(value.text, candidate.range.start)
    }
    if (!manual && anchor == null) return null
    val range = anchor?.range ?: value.selection
    val search = remember(manual) { TextFieldState(initialText = anchor?.query.orEmpty()) }
    var searchMode by remember { mutableStateOf(MemoSearchMode.Fulltext) }
    val query = if (manual) search.text.toString() else checkNotNull(anchor).query
    val references = koinInject<MemoReferenceRepository>()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var insertFailed by remember(value, query) { mutableStateOf(false) }

    fun close() {
        dismissed = triggerStart
        onClose()
    }

    val results = rememberReferenceSearchResults(
        query = query,
        searchMode = searchMode,
        editorId = controller.editingMemo?.id,
    )

    val onSelectCandidate: (ReferenceSearchCandidate, ReferenceInsertMode) -> Unit = { candidate, mode ->
        if (!busy && controller.stillEditing(value)) {
            val quote = mode == ReferenceInsertMode.Quote
            if (quote && controller.editingMemo == null) {
                controller.quoteCandidate(candidate, anchor)
                close()
            } else {
                busy = true
                insertFailed = false
                scope.launch {
                    try {
                        val markdown = references.formatReference(
                            MemoReferenceRequest(
                                targetId = candidate.memo.id,
                                editorId = controller.editingMemo?.id,
                                quote = quote,
                            ),
                        )
                        if (controller.stillEditing(value)) {
                            controller.updateInputValue(referenceInsertion(value, range, markdown, quote))
                            close()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        insertFailed = true
                    } finally {
                        busy = false
                    }
                }
            }
        }
    }

    return if (manual) {
        rememberReferenceSearchPanel(
            search = search,
            searchMode = searchMode,
            onSearchModeChange = { searchMode = it },
            results = results,
            busy = busy,
            insertFailed = insertFailed,
            onSelect = onSelectCandidate,
            onDismiss = { if (!busy) close() },
        )
    } else {
        InputSheetPicker.Suggestions(onDismiss = ::close) {
            InlineReferenceSuggestions(
                query = query,
                results = results,
                busy = busy || state.sourceText != value.text,
                insertFailed = insertFailed,
                onSelect = { onSelectCandidate(it, ReferenceInsertMode.Link) },
                onExpand = onExpand,
                onClose = ::close,
            )
        }
    }
}
