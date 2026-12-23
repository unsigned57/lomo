package com.lomo.ui.component.markdown

import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.markdown.MarkdownRenderBlock
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.model.markdown.MarkdownRenderInline
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class MarkdownImageGroupingTest : UiComponentsFunSpec() {
    init {
        test(
            "given pictures separated by line breaks and whitespace when projected then one gallery retains their order",
        ) {
            val plan = plan(
                paragraph(image("first.png"), MarkdownRenderInline.SoftBreak(span), image("second.png")),
                paragraph(
                    MarkdownRenderInline.Text(span, "  "),
                    image("third.png"),
                    MarkdownRenderInline.HardBreak(span),
                ),
            )

            plan.items.single().shouldBeInstanceOf<MarkdownIrPresentationItem.Gallery>()
                .images.map { it.destination } shouldBe listOf("first.png", "second.png", "third.png")
        }

        test("given text and audio separating pictures when projected then their content stays outside galleries") {
            val plan = plan(
                paragraph(image("first.png")),
                paragraph(MarkdownRenderInline.Text(span, "caption")),
                paragraph(image("voice.m4a", MediaClass.AUDIO)),
                paragraph(image("second.png")),
            )

            plan.items.size shouldBe 4
            plan.items.forEach { it.shouldBeInstanceOf<MarkdownIrPresentationItem.Block>() }
        }

        test("a video between photos stays in source order outside the image pager") {
            val items = plan(
                paragraph(image("a.png"), image("clip.mp4", MediaClass.VIDEO), image("b.png")),
            ).items
            items.map { item ->
                item.shouldBeInstanceOf<MarkdownIrPresentationItem.Block>().display
                    .shouldBeInstanceOf<MarkdownIrBlockDisplay.Paragraph>().mediaGroups.single().single().destination
            } shouldBe listOf("a.png", "clip.mp4", "b.png")
        }

        test("given a caption with multiple pictures when projected then the paragraph media retains one image group") {
            val display = plan(
                paragraph(
                    MarkdownRenderInline.Text(span, "caption"),
                    MarkdownRenderInline.SoftBreak(span),
                    image("first.png"),
                    MarkdownRenderInline.SoftBreak(span),
                    image("second.png"),
                ),
            ).items.single().shouldBeInstanceOf<MarkdownIrPresentationItem.Block>()
                .display.shouldBeInstanceOf<MarkdownIrBlockDisplay.Paragraph>()

            display.text.text.trim() shouldBe "caption"
            display.mediaGroups.single().map { it.destination } shouldBe listOf("first.png", "second.png")
        }

        test(
            "given pictures and audio in one paragraph when projected then the player separates ordered image groups",
        ) {
            val groups = plan(
                paragraph(
                    image("first.png"),
                    image("second.png"),
                    image("voice.m4a", MediaClass.AUDIO),
                    image("third.png"),
                    image("fourth.png"),
                ),
            ).items.flatMap { item ->
                when (item) {
                    is MarkdownIrPresentationItem.Gallery -> listOf(item.images)

                    is MarkdownIrPresentationItem.Block ->
                        item.display.shouldBeInstanceOf<MarkdownIrBlockDisplay.Paragraph>().mediaGroups
                }
            }

            groups.map { group -> group.map { it.destination } } shouldBe listOf(
                listOf("first.png", "second.png"),
                listOf("voice.m4a"),
                listOf("third.png", "fourth.png"),
            )
        }
    }
}

private val span = MarkdownSourceSpan(0uL, 1uL)

private fun image(path: String, mediaClass: MediaClass = MediaClass.IMAGE) =
    MarkdownRenderInline.Image(span, path, null, path, mediaClass)

private fun paragraph(vararg inlines: MarkdownRenderInline) = MarkdownRenderBlock.Paragraph(span, inlines.toList())

private fun plan(vararg blocks: MarkdownRenderBlock) = buildMarkdownIrPresentationPlan(
    MarkdownRenderDocument(1uL, "", emptyList(), emptyList(), blocks.toList()),
)
