package com.lomo.app.testing.fakes

import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.repository.MarkdownWorkspaceRepository

/** Screen fixtures supply renderer results. The engine suite owns Markdown semantics. */
class FakeMarkdownWorkspaceRepository(
    private val onRender: ((String) -> Unit)? = null,
    private val render: (String) -> MarkdownRenderDocument = ::emptyRenderDocument,
) : MarkdownWorkspaceRepository {
    override fun renderMarkdown(content: String): MarkdownRenderDocument {
        onRender?.invoke(content)
        return render(content)
    }

    override suspend fun loadMemoPreviews(
        requests: List<com.lomo.domain.model.MemoPreviewRenderRequest>,
    ): Map<String, MarkdownRenderDocument> = requests.associate { request ->
        request.memoId to renderMarkdown(request.expectedBodyPreview)
    }
}

/**
 * @param dispatcherProvider specs that drive the mapper through virtual time (mutation markers,
 *   paging transforms asserted after runCurrent) pass their own dispatcher so the background-map
 *   lane stays on the test scheduler; pure mapper suites keep the real default lane.
 */
fun testMemoUiMapper(
    workspace: MarkdownWorkspaceRepository = FakeMarkdownWorkspaceRepository(),
    dispatcherProvider: com.lomo.domain.usecase.DispatcherProvider =
        com.lomo.domain.usecase.DispatcherProvider.Default,
): com.lomo.app.feature.main.MemoUiMapper = com.lomo.app.feature.main.MemoUiMapper(
    dispatcherProvider = dispatcherProvider,
    markdownWorkspaceRepository = workspace,
)

fun emptyRenderDocument(source: String = ""): MarkdownRenderDocument = MarkdownRenderDocument(
    sourceByteLength = source.encodeToByteArray().size.toULong(),
    plainText = source,
    tagNames = emptyList(),
    attachments = emptyList(),
    blocks = emptyList(),
)
