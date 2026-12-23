package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import com.lomo.ui.component.input.InputEditorDisplayMode
import io.kotest.matchers.shouldBe

class MemoEditorDisplayModeInterruptionPolicyTest : AppFunSpec() {
    init {
        test("preview return followed by collapse keeps a single focus request") {
            val controller = MemoEditorController()

            controller.openForCreate("draft")
            controller.setExpanded(true)
            controller.updateDisplayMode(InputEditorDisplayMode.Preview)

            val previewToken = controller.focusRequestToken

            controller.updateDisplayMode(InputEditorDisplayMode.Edit)
            controller.setExpanded(false)

            (controller.displayMode) shouldBe (InputEditorDisplayMode.Edit)
            (controller.mode) shouldBe (MemoEditorMode.Compact)
            (controller.focusRequestToken) shouldBe (previewToken + 1L)
        }
    }
}
