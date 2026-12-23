package com.lomo.ui.component.input

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class InputSheetMarkdownFormattingInsertionTest : UiComponentsFunSpec() {
    init {
        test("underline insertion wraps the selected text and preserves inner selection") {
            val result =
                buildWrappedSelectionInsertionValue(
                    inputValue = TextFieldValue("before focus after", TextRange(7, 12)),
                    prefix = "<u>",
                    suffix = "</u>",
                )

            (result.text) shouldBe ("before <u>focus</u> after")
            (result.selection) shouldBe (TextRange(10, 15))
        }

        test("underline insertion at collapsed cursor inserts empty tags and places cursor inside") {
            val result =
                buildWrappedSelectionInsertionValue(
                    inputValue = TextFieldValue("before after", TextRange(7)),
                    prefix = "<u>",
                    suffix = "</u>",
                )

            (result.text) shouldBe ("before <u></u>after")
            (result.selection) shouldBe (TextRange(10))
        }

        test("underline insertion normalizes reversed selections") {
            val result =
                buildWrappedSelectionInsertionValue(
                    inputValue = TextFieldValue("abcde", TextRange(4, 1)),
                    prefix = "<u>",
                    suffix = "</u>",
                )

            (result.text) shouldBe ("a<u>bcd</u>e")
            (result.selection) shouldBe (TextRange(4, 7))
        }

        test("tag insertion uses the middle cursor as insertion point") {
            val result = buildTagInsertionValue(TextFieldValue("alpha omega", TextRange(6)), "tag")

            result.text shouldBe "alpha #tag omega"
            result.selection shouldBe TextRange(11)
        }

        test("tag insertion replaces the selected range and places cursor after tag") {
            val result = buildTagInsertionValue(TextFieldValue("alpha selected omega", TextRange(6, 14)), "tag")

            result.text shouldBe "alpha #tag omega"
            result.selection shouldBe TextRange(11)
        }

        test("tag insertion preserves empty and end cursor append behavior") {
            buildTagInsertionValue(TextFieldValue("", TextRange(0)), "tag") shouldBe
                TextFieldValue("#tag ", TextRange(5))

            buildTagInsertionValue(TextFieldValue("alpha", TextRange(5)), "tag") shouldBe
                TextFieldValue("alpha #tag ", TextRange(11))
        }
    }
}
