package com.lomo.ui.component.markdown

import com.lomo.domain.model.markdown.MarkdownRenderBlock
import com.lomo.domain.model.markdown.MarkdownRenderInline

data class MarkdownMemoQuoteSource(val label: String, val target: String)

internal fun buildBlockQuoteDisplay(
    block: MarkdownRenderBlock.BlockQuote,
    completedTask: Boolean,
    listDepth: Int,
): MarkdownIrBlockDisplay {
    val attribution = extractMemoQuoteAttribution(block.blocks.lastOrNull())
    if (attribution != null) {
        val bodyBlocks =
            block.blocks.dropLast(1).flatMap(::splitPlaybackParagraph).map {
                buildMarkdownIrBlockDisplay(it, completedTask, listDepth)
            }
        return MarkdownIrBlockDisplay.MemoQuote(blocks = bodyBlocks, source = attribution)
    }
    return MarkdownIrBlockDisplay.BlockQuote(
        blocks = block.blocks.flatMap(::splitPlaybackParagraph).map {
            buildMarkdownIrBlockDisplay(it, completedTask, listDepth)
        },
    )
}

internal fun extractMemoQuoteAttribution(block: MarkdownRenderBlock?): MarkdownMemoQuoteSource? {
    val paragraph = block as? MarkdownRenderBlock.Paragraph ?: return null
    val meaningful = paragraph.inlines.filterNot { inline ->
        inline is MarkdownRenderInline.Text && inline.text.isBlank()
    }
    val link = meaningful.lastOrNull() as? MarkdownRenderInline.WikiReference ?: return null
    val prefix = buildString {
        for (inline in meaningful.dropLast(1)) {
            if (inline !is MarkdownRenderInline.Text) return null
            append(inline.text)
        }
    }
    if (prefix.trim() != "—") return null
    val label = link.inlines.toPlainText().trim().ifBlank { link.target }
    return MarkdownMemoQuoteSource(label = label, target = link.target)
}
