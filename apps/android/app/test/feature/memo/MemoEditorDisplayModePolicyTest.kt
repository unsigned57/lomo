package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import com.lomo.ui.component.input.InputEditorDisplayMode
import io.kotest.matchers.shouldBe

class MemoEditorDisplayModePolicyTest : AppFunSpec() {
    init {
        test("preview transitions keep editor session consistent and reset on collapse or close") {
            val controller = MemoEditorController()

            controller.openForCreate("draft")
            val initialFocusRequestToken = controller.focusRequestToken

            (controller.displayMode) shouldBe (InputEditorDisplayMode.Edit)

            controller.setExpanded(true)
            controller.updateDisplayMode(InputEditorDisplayMode.Preview)

            (controller.displayMode) shouldBe (InputEditorDisplayMode.Preview)
            (controller.focusRequestToken) shouldBe (initialFocusRequestToken)

            controller.updateDisplayMode(InputEditorDisplayMode.Edit)

            (controller.displayMode) shouldBe (InputEditorDisplayMode.Edit)
            (controller.focusRequestToken) shouldBe (initialFocusRequestToken + 1L)

            controller.updateDisplayMode(InputEditorDisplayMode.Preview)
            controller.setExpanded(false)
            (controller.displayMode) shouldBe (InputEditorDisplayMode.Edit)

            controller.setExpanded(true)
            controller.updateDisplayMode(InputEditorDisplayMode.Preview)
            controller.close()
            (controller.displayMode) shouldBe (InputEditorDisplayMode.Edit)
        }
    }
}
