package com.lomo.app.feature.memo

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MemoEditorListEditingTest : AppFunSpec() {
    init {
        test("given ordered siblings when inserting in the middle then numbering and undo stay coherent") {
            val controller = MemoEditorController()
            controller.openForCreate("1. first\n2. second\n3. third")
            controller.updateInputValue(TextFieldValue("1. first\n\n2. second\n3. third", TextRange(9)))
            controller.inputValue.text shouldBe "1. first\n2. \n3. second\n4. third"
            controller.inputValue.selection shouldBe TextRange(12)
            controller.undo()
            controller.inputValue.text shouldBe "1. first\n2. second\n3. third"
            controller.redo()
            controller.inputValue.text shouldBe "1. first\n2. \n3. second\n4. third"
        }
        test("given nested and separate lists when inserting then renumber only the current sibling run") {
            val controller = MemoEditorController()
            controller.openForCreate("9. first\n10. second\n    1. child\n11. third\n\noutside\n\n1. separate")
            controller.updateInputValue(
                TextFieldValue(
                    "9. first\n\n10. second\n    1. child\n11. third\n\noutside\n\n1. separate",
                    TextRange(9),
                ),
            )
            controller.inputValue.text shouldBe
                "9. first\n10. \n11. second\n    1. child\n12. third\n\noutside\n\n1. separate"
            controller.inputValue.selection shouldBe TextRange(13)
        }
        test("given a code fence when entering after an ordered looking line then no list edit occurs") {
            val controller = MemoEditorController()
            controller.openForCreate("```\n1. literal")
            val entered = "```\n1. literal\n"
            controller.updateInputValue(TextFieldValue(entered, TextRange(entered.length)))
            controller.inputValue.text shouldBe entered
        }
    }
}
