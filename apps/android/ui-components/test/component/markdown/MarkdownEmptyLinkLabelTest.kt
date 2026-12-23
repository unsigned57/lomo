package com.lomo.ui.component.markdown

import androidx.compose.ui.text.LinkAnnotation
import com.lomo.domain.model.markdown.MarkdownRenderInline
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MarkdownEmptyLinkLabelTest : UiComponentsFunSpec() {
    init {
        test("given empty web and location labels when projected then destinations remain visible and clickable") {
            listOf("https://example.com", "geo:31.2304,121.4737").forEach { destination ->
                val text = listOf(
                    MarkdownRenderInline.Link(MarkdownSourceSpan(0uL, 30uL), destination, null, emptyList()),
                )
                    .toAnnotatedText()
                text.text shouldBe destination
                text.getLinkAnnotations(0, text.length).single().item shouldBe LinkAnnotation.Url(destination)
            }
        }

        test("adjacent wiki links keep separate targets while a titled Markdown link stays a URL") {
            val span = MarkdownSourceSpan(0uL, 32uL)
            val label = listOf(MarkdownRenderInline.Text(span, "run"))
            val text = listOf(
                MarkdownRenderInline.WikiReference(span, "day#09:10", label),
                MarkdownRenderInline.WikiReference(span, "day#11:15", label),
                MarkdownRenderInline.Link(span, "day.md", "09:10", label),
            ).toAnnotatedText()
            val links = text.getLinkAnnotations(0, text.length)
            links.map { it.start to it.end } shouldBe listOf(0 to 3, 3 to 6, 6 to 9)
            links.map { it.item } shouldBe listOf(
                LinkAnnotation.Clickable("day#09:10", linkInteractionListener = null),
                LinkAnnotation.Clickable("day#11:15", linkInteractionListener = null),
                LinkAnnotation.Url("day.md"),
            )
        }

        test("given an authored label when projected then label and destination are preserved") {
            val text = listOf(
                MarkdownRenderInline.Link(
                    MarkdownSourceSpan(0uL, 30uL),
                    "geo:31,121",
                    null,
                    listOf(MarkdownRenderInline.Text(MarkdownSourceSpan(1uL, 8uL), "Shanghai")),
                ),
            ).toAnnotatedText()
            text.text shouldBe "Shanghai"
            text.getLinkAnnotations(0, text.length).single().item shouldBe LinkAnnotation.Url("geo:31,121")
        }
    }
}
