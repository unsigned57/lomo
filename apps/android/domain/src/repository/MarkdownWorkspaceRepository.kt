package com.lomo.domain.repository

import com.lomo.domain.model.MemoPreviewRenderRequest
import com.lomo.domain.model.markdown.MarkdownRenderDocument

/**
 * Domain-facing Markdown capability owned by the active Rust workspace engine session.
 *
 * Rendering a draft also works before selecting a library. Stored previews require a readable mount. The returned
 * document is the validated, presentation-safe projection of the owner IR; consumers must never
 * parse [content] again or fall back to raw Markdown semantics.
 */
interface MarkdownWorkspaceRepository {
    fun renderMarkdown(content: String): MarkdownRenderDocument

    suspend fun loadMemoPreviews(requests: List<MemoPreviewRenderRequest>): Map<String, MarkdownRenderDocument>
}
