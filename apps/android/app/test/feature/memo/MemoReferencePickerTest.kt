package com.lomo.app.feature.memo

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.repository.MemoReferenceLink
import io.kotest.matchers.shouldBe

class MemoReferencePickerTest : AppFunSpec() {
    init {
        test("typing a Chinese query replaces only the trigger and preserves both sides and the cursor") {
            val prefix = "🏃想起"
            val text = "$prefix@晨跑，明天继续"
            val value = TextFieldValue(text, TextRange(prefix.length + 3))
            val trigger = checkNotNull(referenceTrigger(value))
            trigger.query shouldBe "晨跑"
            val link = "[[2026_12_14#09:30|晨跑]]"
            val updated = referenceInsertion(value, trigger.range, link, false)
            updated.text shouldBe "$prefix$link，明天继续"
            updated.selection shouldBe TextRange(prefix.length + link.length)
        }

        test("email dates escaped at signs and complete words leave ordinary text alone") {
            listOf("name@example", "@2026-07-18-09:00", "\\@run", "@晨跑。", "@run ").forEach {
                referenceTrigger(TextFieldValue(it, TextRange(it.length))) shouldBe null
            }
            referenceTrigger(TextFieldValue("@", TextRange(1))) shouldBe ReferenceTrigger(TextRange(0, 1), "")
        }

        test("wiki completion accepts spaces and dates and consumes an existing closing pair") {
            val value = TextFieldValue("see [[2026 daily]] later", TextRange(16))
            val trigger = checkNotNull(referenceTrigger(value))
            trigger.query shouldBe "2026 daily"
            val inserted = referenceInsertion(value, trigger.range, "[[plan|today]]", false)
            inserted.text shouldBe "see [[plan|today]] later"
            inserted.selection shouldBe TextRange(18)
            referenceTrigger(TextFieldValue("[[", TextRange(2))) shouldBe ReferenceTrigger(TextRange(0, 2), "")
        }

        test("images, completed links, aliases and escaped wiki markers leave the editor alone") {
            listOf("![[clip", "\\[[literal", "[[done]]", "[[target|label", "[[target#12:34", "[[a\nnext").forEach {
                referenceTrigger(TextFieldValue(it, TextRange(it.length))) shouldBe null
            }
        }

        test("a quotation ends before the next paragraph even with a reversed selection") {
            val value = TextFieldValue("a@runb", TextRange(5, 1))
            val updated = referenceInsertion(value, value.selection, "> run", true)
            updated.text shouldBe "a\n\n> run\n\nb"
            updated.selection shouldBe TextRange(updated.text.lastIndex)
        }

        test("a late match stays visible and case folding never shifts highlight offsets") {
            val text = "İstanbul " + "沿途的风景".repeat(30) + "Morning run"
            val highlighted = buildReferenceHighlightAnnotatedString(text, "morning", Color.Yellow, Color.Black)
            val match = highlighted.spanStyles.single()
            highlighted.text.substring(match.start, match.end) shouldBe "Morning"
            (match.start < 32) shouldBe true
            highlighted.text.startsWith("…") shouldBe true
        }

        test("multi-token search queries highlight every case-insensitive match without dropping text") {
            val highlighted =
                buildReferenceHighlightAnnotatedString(
                    text = "Morning Run plan for Tantivy search",
                    query = "  run   tantivy ",
                    highlightBackground = Color.Yellow,
                    highlightForeground = Color.Black,
                )

            highlighted.text shouldBe "Morning Run plan for Tantivy search"
            highlighted.spanStyles.map { it.start to it.end } shouldBe listOf(8 to 11, 21 to 28)
            highlighted.spanStyles.all {
                it.item.background == Color.Yellow &&
                    it.item.color == Color.Black &&
                    it.item.fontWeight == FontWeight.SemiBold
            } shouldBe true
        }

        test(
            "preview text normalization collapses blank lines and falls back to raw content when plain text is blank",
        ) {
            extractReferenceCandidatePreviewText("  Line 1  \n\n  Line   2\t", "raw") shouldBe "Line 1 Line 2"
            extractReferenceCandidatePreviewText("   \n ", "![photo](a.jpg)") shouldBe "![photo](a.jpg)"
        }

        test("reference subtitles show the linked journal time or the file name") {
            formatReferenceLinkSubtitle(MemoReferenceLink("2026/note/2026_12_14#09:30")) shouldBe "2026-12-14 09:30"
            formatReferenceLinkSubtitle(MemoReferenceLink("项目计划")) shouldBe "项目计划"
        }

        test("removing trigger token preserves surrounding text and places cursor at deletion point") {
            val value = TextFieldValue("Idea @run tomorrow", TextRange(9))
            val trigger = checkNotNull(referenceTrigger(value))
            val cleaned = removeReferenceTriggerRange(value, trigger.range)
            cleaned.text shouldBe "Idea  tomorrow"
            cleaned.selection shouldBe TextRange(5)
        }

        test("pending quote attaches without mutating draft text and clears cleanly on cancel or close") {
            val controller = MemoEditorController()
            val first = PendingMemoQuote("memo-1", "2026-12-17 09:30", "Morning run plan")
            val second = PendingMemoQuote("memo-2", "2026-12-17 10:00", "Evening stretch", selection = "stretch")

            controller.attachQuote(first, createDraftText = "Existing draft")
            controller.isVisible shouldBe true
            controller.inputValue.text shouldBe "Existing draft"
            controller.pendingQuote shouldBe first

            controller.attachQuote(second, createDraftText = "Ignored while open")
            controller.inputValue.text shouldBe "Existing draft"
            controller.pendingQuote shouldBe second

            controller.clearPendingQuote()
            controller.pendingQuote shouldBe null
            controller.inputValue.text shouldBe "Existing draft"

            controller.attachQuote(first)
            controller.close() shouldBe true
            controller.pendingQuote shouldBe null
            controller.isVisible shouldBe false
        }

        test("composing quoted memo content handles quote-only and quote-with-body submissions") {
            val quoteMarkdown = "> Morning run\n>\n> — [[2026_12_17#09:30|2026-12-17 09:30]]"
            composeQuotedMemoContent(quoteMarkdown, "   ") shouldBe quoteMarkdown
            composeQuotedMemoContent(quoteMarkdown, "  Start with two miles  ") shouldBe
                "$quoteMarkdown\n\nStart with two miles"
        }
    }
}
