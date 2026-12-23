package com.lomo.domain.usecase

import com.lomo.domain.model.ShareCardContent
import com.lomo.domain.model.markdown.MarkdownRenderDocument

/** Preserve the full renderer output for layout and let an explicit tag selection take precedence. */
class PrepareShareCardContentUseCase {
    operator fun invoke(document: MarkdownRenderDocument, sourceTags: List<String>): ShareCardContent {
        val tags = normalize(sourceTags).ifEmpty { normalize(document.tagNames) }
        val body = tags.fold(document.plainText) { text, tag ->
            val token = Regex("""(^|\s)#${Regex.escape(tag.trim().trimStart('#'))}(?=\s|$)""")
            token.replace(text) { match -> if (match.value.first().isWhitespace()) " " else "" }
        }
        return ShareCardContent(tags, body.trim())
    }

    private fun normalize(tags: List<String>): List<String> = tags
        .asSequence()
        .map { it.trim().trimStart('#') }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()
}
