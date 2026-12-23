package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.markdown.MarkdownRenderBlock
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.model.markdown.MarkdownRenderInline
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.ui.component.input.inputEditorVisibleText
import com.lomo.ui.component.input.removeInputTextRange
import io.kotest.matchers.shouldBe
import java.time.LocalDateTime

class MemoEditorReminderProjectionTest : AppFunSpec() {
    init {
        test("Chinese Wiki aliases after emoji and metadata use the parser's source offsets") {
            val reminder = "@2026-11-07-10:30"
            val prefix = "🏃 $reminder 看 "
            val label = "河边晨跑"
            val target = "🏔️/计划#07:35"
            val link = "[[$target|$label]]"
            val source = "$prefix$link 且代码 `[[literal]]`"
            fun span(text: String): MarkdownSourceSpan {
                val start = source.substringBefore(text).encodeToByteArray().size.toULong()
                return MarkdownSourceSpan(start, start + text.encodeToByteArray().size.toULong())
            }
            val all = span(source)
            val nodes = listOf(
                MarkdownRenderInline.Reminder(span(reminder), reminder),
                MarkdownRenderInline.WikiReference(
                    span(link),
                    target,
                    listOf(MarkdownRenderInline.Text(span(label), label)),
                ),
                MarkdownRenderInline.Code(span("`[[literal]]`"), "[[literal]]"),
            )
            val document = MarkdownRenderDocument(
                all.endByte,
                "",
                emptyList(),
                emptyList(),
                listOf(MarkdownRenderBlock.Paragraph(all, nodes)),
            )
            val annotations = projectMemoEditorAnnotations(source, document) { LocalDateTime.of(2026, 11, 7, 10, 30) }
            val wiki = annotations.links.single()
            source.substring(wiki.range.start, wiki.range.end) shouldBe link
            source.substring(wiki.label.start, wiki.label.end) shouldBe label
            annotations.reminders.single().label shouldBe "2026-11-07 10:30"
        }

        test("given Unicode source when a reminder is cancelled then offsets and undo preserve the rest") {
            val prefix = "你好😀 "
            val token = "@2026-11-07-10:30"
            val suffix = " 正文"
            val source = prefix + token + suffix
            val all = MarkdownSourceSpan(0uL, source.encodeToByteArray().size.toULong())
            val tokenSpan = MarkdownSourceSpan(
                prefix.encodeToByteArray().size.toULong(),
                (prefix + token).encodeToByteArray().size.toULong(),
            )
            val document = MarkdownRenderDocument(
                all.endByte,
                "",
                emptyList(),
                emptyList(),
                listOf(
                    MarkdownRenderBlock.Paragraph(all, listOf(MarkdownRenderInline.Reminder(tokenSpan, token))),
                ),
            )
            val chips = projectMemoEditorAnnotations(
                source,
                document,
                { LocalDateTime.of(2026, 11, 7, 10, 30) },
            ).reminders
            chips.single().label shouldBe "2026-11-07 10:30"
            inputEditorVisibleText(source, chips.map { it.range }) shouldBe prefix.trimEnd() + suffix
            val controller = MemoEditorController()
            controller.openForCreate(source)
            controller.updateInputValue(removeInputTextRange(controller.inputValue, source, chips.single().range))
            controller.inputValue.text shouldBe prefix.trimEnd() + suffix
            controller.undo()
            controller.inputValue.text shouldBe source
            controller.redo()
            controller.inputValue.text shouldBe prefix.trimEnd() + suffix
        }
        test("given reminder-like code when projecting then no date decoder is called") {
            val source = "@2026-11-07-10:30"
            val span = MarkdownSourceSpan(0uL, source.length.toULong())
            val document = MarkdownRenderDocument(
                span.endByte,
                "",
                emptyList(),
                emptyList(),
                listOf(MarkdownRenderBlock.CodeBlock(span, null, source)),
            )
            projectMemoEditorAnnotations(
                source,
                document,
                { error("Code is not reminder metadata") },
            ).reminders shouldBe emptyList()
        }
    }
}
