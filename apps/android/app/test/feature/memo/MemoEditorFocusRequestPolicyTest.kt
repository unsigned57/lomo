package com.lomo.app.feature.memo

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.verifiedEditSession
import com.lomo.domain.model.Memo
import io.kotest.matchers.shouldBe

class MemoEditorFocusRequestPolicyTest : AppFunSpec() {
    init {
        test("open and ensure visible entry points advance the focus request token") {
            val controller = MemoEditorController()
            val memo =
                Memo(
                    id = "memo-1",
                    timestamp = 10L,
                    content = "existing body",
                    rawContent = "- 10:00 existing body",
                    dateKey = "2026_03_26",
                )

            (controller.focusRequestToken) shouldBe (0L)

            controller.openForCreate("draft")
            (controller.focusRequestToken) shouldBe (1L)

            controller.openForEdit(memo.verifiedEditSession())
            (controller.focusRequestToken) shouldBe (2L)

            controller.ensureVisible()
            (controller.focusRequestToken) shouldBe (3L)
        }
    }

    init {
        test("content only mutations keep the current focus request token") {
            val controller = MemoEditorController()

            controller.openForCreate("draft")
            val initialToken = controller.focusRequestToken

            controller.appendMarkdownBlock("- [ ] todo")
            controller.appendImageMarkdown("images/cover.jpg")
            controller.updateInputValue(TextFieldValue("manual", TextRange(2)))

            (controller.focusRequestToken) shouldBe (initialToken)
        }
    }
}
