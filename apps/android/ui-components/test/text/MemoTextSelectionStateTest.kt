package com.lomo.ui.text

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoTextSelectionStateTest : UiComponentsFunSpec() {
    init {
        test("selected text uses original offsets without layout spacing") {
            val text = "中文 review memo"
            val state = MemoTextSelectionState(anchorOffset = 0, focusOffset = 9)

            state.selectedRange shouldBe (0 until 9)
            state.selectedText(text) shouldBe "中文 review"
        }

        test("selection normalizes reversed drag direction") {
            val text = "今天 review memo"
            val state = MemoTextSelectionState(anchorOffset = 10, focusOffset = 3)

            state.selectedRange shouldBe (3 until 10)
            state.selectedText(text) shouldBe "review "
        }

        test("collapsed and cleared selections copy no text") {
            val text = "不会复制"
            val collapsed = MemoTextSelectionState(anchorOffset = 2, focusOffset = 2)

            collapsed.selectedText(text) shouldBe ""
            collapsed.clear().hasSelection shouldBe false
        }
    }
}
