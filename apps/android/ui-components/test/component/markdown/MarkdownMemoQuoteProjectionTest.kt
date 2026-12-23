package com.lomo.ui.component.markdown

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.lomo.domain.model.markdown.MarkdownRenderBlock
import com.lomo.domain.model.markdown.MarkdownRenderInline
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.ui.testing.UiComponentsFunSpec
import com.lomo.ui.text.resolveMemoTextSelectionToolbarTopLeft
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class MarkdownMemoQuoteProjectionTest : UiComponentsFunSpec() {
    init {
        test("given blockquote ending with memo reference attribution when projected then emits MemoQuote card") {
            val block =
                MarkdownRenderBlock.BlockQuote(
                    sourceSpan = span(),
                    blocks = listOf(
                        MarkdownRenderBlock.Paragraph(
                            sourceSpan = span(),
                            inlines = listOf(MarkdownRenderInline.Text(span(), "Morning run plan")),
                        ),
                        MarkdownRenderBlock.Paragraph(
                            sourceSpan = span(),
                            inlines = listOf(
                                MarkdownRenderInline.Text(span(), "— "),
                                MarkdownRenderInline.WikiReference(
                                    sourceSpan = span(),
                                    target = "2026_12_17#09:30",
                                    inlines = listOf(MarkdownRenderInline.Text(span(), "2026-12-17 09:30")),
                                ),
                            ),
                        ),
                    ),
                )

            val projected = buildMarkdownIrBlockDisplay(block).shouldBeInstanceOf<MarkdownIrBlockDisplay.MemoQuote>()
            assertSoftly(projected) {
                blocks.size shouldBe 1
                blocks.single().shouldBeInstanceOf<MarkdownIrBlockDisplay.Paragraph>().text.text shouldBe
                    "Morning run plan"
                source shouldBe MarkdownMemoQuoteSource(
                    label = "2026-12-17 09:30",
                    target = "2026_12_17#09:30",
                )
            }
        }

        test("given ordinary blockquote or web link attribution when projected then remains standard BlockQuote") {
            val webAttributed =
                MarkdownRenderBlock.BlockQuote(
                    sourceSpan = span(),
                    blocks = listOf(
                        MarkdownRenderBlock.Paragraph(
                            sourceSpan = span(),
                            inlines = listOf(MarkdownRenderInline.Text(span(), "A literary quote")),
                        ),
                        MarkdownRenderBlock.Paragraph(
                            sourceSpan = span(),
                            inlines = listOf(
                                MarkdownRenderInline.Text(span(), "— "),
                                MarkdownRenderInline.Link(
                                    sourceSpan = span(),
                                    destination = "https://example.com/book",
                                    title = "Book",
                                    inlines = listOf(MarkdownRenderInline.Text(span(), "Author")),
                                ),
                            ),
                        ),
                    ),
                )

            val projected = buildMarkdownIrBlockDisplay(webAttributed)
                .shouldBeInstanceOf<MarkdownIrBlockDisplay.BlockQuote>()
            projected.blocks.size shouldBe 2
        }

        test("given attribution-only memo quote when projected then emits MemoQuote with empty body") {
            val block =
                MarkdownRenderBlock.BlockQuote(
                    sourceSpan = span(),
                    blocks = listOf(
                        MarkdownRenderBlock.Paragraph(
                            sourceSpan = span(),
                            inlines = listOf(
                                MarkdownRenderInline.Text(span(), "— "),
                                MarkdownRenderInline.WikiReference(
                                    sourceSpan = span(),
                                    target = "2026_12_17#09:30:00",
                                    inlines = listOf(MarkdownRenderInline.Text(span(), "2026-12-17 09:30:00")),
                                ),
                            ),
                        ),
                    ),
                )

            val projected = buildMarkdownIrBlockDisplay(block).shouldBeInstanceOf<MarkdownIrBlockDisplay.MemoQuote>()
            projected.blocks.shouldBeEmpty()
            projected.source.target shouldBe "2026_12_17#09:30:00"
        }

        test("selection toolbar anchors above selection and flips below when top edge has insufficient room") {
            val above =
                resolveMemoTextSelectionToolbarTopLeft(
                    anchorPx = Offset(300f, 400f),
                    focusPx = Offset(500f, 400f),
                    windowSize = IntSize(1080, 1920),
                    popupSize = IntSize(260, 80),
                    topClearancePx = 36f,
                    bottomClearancePx = 28f,
                    edgeMarginPx = 12,
                )
            above shouldBe IntOffset(x = 270, y = 284)

            val flippedBelow =
                resolveMemoTextSelectionToolbarTopLeft(
                    anchorPx = Offset(20f, 60f),
                    focusPx = Offset(40f, 60f),
                    windowSize = IntSize(1080, 1920),
                    popupSize = IntSize(260, 80),
                    topClearancePx = 36f,
                    bottomClearancePx = 28f,
                    edgeMarginPx = 12,
                )
            flippedBelow shouldBe IntOffset(x = 12, y = 88)
        }
    }

    private fun span(): MarkdownSourceSpan = MarkdownSourceSpan(0u, 1u)
}
