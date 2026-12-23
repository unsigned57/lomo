package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MemoEditorFocusStabilityTest : AppFunSpec() {
    init {
        test("expanding and collapsing current session keeps the existing focus request token") {
            val controller = MemoEditorController()

            controller.openForCreate("draft")
            val initialFocusRequestToken = controller.focusRequestToken

            controller.setExpanded(true)
            (controller.focusRequestToken) shouldBe (initialFocusRequestToken)

            controller.setExpanded(false)
            (controller.focusRequestToken) shouldBe (initialFocusRequestToken)
        }
    }
}
