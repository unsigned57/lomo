package com.lomo.ui.component.input

import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.ui.component.markdown.MarkdownRenderState
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class InputEditorPreviewContentPolicyTest : UiComponentsFunSpec() {
    init {
        test("given blank input when preview resolves then blank presentation wins") {
            resolveInputEditorPreviewPresentation(
                inputText = "",
                renderState = MarkdownRenderState.Pending,
            ) shouldBe InputEditorPreviewPresentation.Blank
        }

        test("given non-blank input when render is pending then loading remains observable") {
            resolveInputEditorPreviewPresentation(
                inputText = "# Title",
                renderState = MarkdownRenderState.Pending,
            ) shouldBe InputEditorPreviewPresentation.Pending
        }

        test("given typed document when preview resolves then exact owner document is selected") {
            val document = emptyDocument(plainText = "Title")

            val presentation =
                resolveInputEditorPreviewPresentation(
                    inputText = "# Title",
                    renderState = MarkdownRenderState.Ready(document),
                ).shouldBeInstanceOf<InputEditorPreviewPresentation.Ready>()

            presentation.document shouldBe document
        }

        test("given render failure when preview resolves then raw input is not selected") {
            resolveInputEditorPreviewPresentation(
                inputText = "# Title",
                renderState = MarkdownRenderState.Failed(code = "workspace_not_ready"),
            ) shouldBe InputEditorPreviewPresentation.Failed
        }
    }

    private fun emptyDocument(plainText: String) = MarkdownRenderDocument(
        sourceByteLength = plainText.encodeToByteArray().size.toULong(),
        plainText = plainText,
        tagNames = emptyList(),
        attachments = emptyList(),
        blocks = emptyList(),
    )
}
