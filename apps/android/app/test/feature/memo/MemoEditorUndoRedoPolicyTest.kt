package com.lomo.app.feature.memo

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MemoEditorUndoRedoPolicyTest : AppFunSpec() {
    init {
        test("undo and redo traverse text snapshots and clear redo after a fresh edit") {
            val controller = MemoEditorController()

            controller.openForCreate("one")
            controller.updateInputValue(TextFieldValue("one two", TextRange(7)))
            controller.updateInputValue(TextFieldValue("one two three", TextRange(13)))

            ((controller.canUndo)) shouldBe true
            ((controller.canRedo)) shouldBe false

            controller.undo()

            (controller.inputValue.text) shouldBe ("one two")
            (controller.inputValue.selection) shouldBe (TextRange(7))
            ((controller.canUndo)) shouldBe true
            ((controller.canRedo)) shouldBe true

            controller.undo()

            (controller.inputValue.text) shouldBe ("one")
            (controller.inputValue.selection) shouldBe (TextRange(3))
            ((controller.canUndo)) shouldBe false
            ((controller.canRedo)) shouldBe true

            controller.redo()

            (controller.inputValue.text) shouldBe ("one two")
            ((controller.canUndo)) shouldBe true
            ((controller.canRedo)) shouldBe true

            controller.updateInputValue(TextFieldValue("replacement", TextRange(11)))

            (controller.inputValue.text) shouldBe ("replacement")
            ((controller.canUndo)) shouldBe true
            ((controller.canRedo)) shouldBe false
        }

        test("undo history drops the oldest snapshots once the depth limit is exceeded") {
            val controller = MemoEditorController()

            controller.openForCreate("v0")
            // 120 edits push the previous values v0..v119 onto the undo stack.
            for (step in 1..120) {
                val value = "v$step"
                controller.updateInputValue(TextFieldValue(value, TextRange(value.length)))
            }

            var undoCount = 0
            while (controller.canUndo) {
                controller.undo()
                undoCount += 1
            }

            // The stack is bounded at 100 entries, so the twenty oldest snapshots (v0..v19)
            // were dropped and undo stops at v20 instead of walking back to v0.
            undoCount shouldBe 100
            (controller.inputValue.text) shouldBe ("v20")
            ((controller.canRedo)) shouldBe true
        }
    }
}
