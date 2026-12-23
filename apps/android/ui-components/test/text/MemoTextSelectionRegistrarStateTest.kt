package com.lomo.ui.text

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoTextSelectionRegistrarStateTest : UiComponentsFunSpec() {
    init {
        test("registrar reports no selection before beginSelection is called") {
            val registrar = MemoTextSelectionRegistrar()

            registrar.hasSelection shouldBe false
        }

        test("registrar reports an active selection synchronously after beginSelection") {
            val registrar = MemoTextSelectionRegistrar()

            registrar.beginSelection(blockKey = "block", range = 3..8)

            registrar.hasSelection shouldBe true
        }

        test("registrar reports no selection synchronously after clear") {
            val registrar = MemoTextSelectionRegistrar()
            registrar.beginSelection(blockKey = "block", range = 0..2)
            registrar.hasSelection shouldBe true

            registrar.clear()

            registrar.hasSelection shouldBe false
        }
    }
}
