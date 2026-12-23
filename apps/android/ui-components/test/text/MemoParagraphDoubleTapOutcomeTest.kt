package com.lomo.ui.text

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoParagraphDoubleTapOutcomeTest : UiComponentsFunSpec() {
    init {
        test("double-tap without any selection opens the editor without clearing") {
            val outcome =
                resolveMemoParagraphDoubleTapOutcome(
                    hasDoubleClickHandler = true,
                    paragraphHasSelection = false,
                    scopeHasSelection = false,
                )

            outcome shouldBe MemoParagraphDoubleTapOutcome.OpenEditor(clearSelectionFirst = false)
        }

        test("double-tap on the paragraph that owns the selection opens the editor and clears the selection") {
            val outcome =
                resolveMemoParagraphDoubleTapOutcome(
                    hasDoubleClickHandler = true,
                    paragraphHasSelection = true,
                    scopeHasSelection = true,
                )

            outcome shouldBe MemoParagraphDoubleTapOutcome.OpenEditor(clearSelectionFirst = true)
        }

        test("double-tap on a paragraph not in the selection still opens the editor and clears scope selection") {
            val outcome =
                resolveMemoParagraphDoubleTapOutcome(
                    hasDoubleClickHandler = true,
                    paragraphHasSelection = false,
                    scopeHasSelection = true,
                )

            outcome shouldBe MemoParagraphDoubleTapOutcome.OpenEditor(clearSelectionFirst = true)
        }

        test("double-tap with no editor wired is ignored regardless of selection state") {
            val outcomeIdle =
                resolveMemoParagraphDoubleTapOutcome(
                    hasDoubleClickHandler = false,
                    paragraphHasSelection = false,
                    scopeHasSelection = false,
                )
            val outcomeWithSelection =
                resolveMemoParagraphDoubleTapOutcome(
                    hasDoubleClickHandler = false,
                    paragraphHasSelection = false,
                    scopeHasSelection = true,
                )

            outcomeIdle shouldBe MemoParagraphDoubleTapOutcome.Ignore
            outcomeWithSelection shouldBe MemoParagraphDoubleTapOutcome.Ignore
        }
    }
}
