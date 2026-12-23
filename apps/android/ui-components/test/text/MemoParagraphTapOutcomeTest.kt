package com.lomo.ui.text

import androidx.compose.ui.text.LinkAnnotation
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoParagraphTapOutcomeTest : UiComponentsFunSpec() {
    init {
        val link = LinkAnnotation.Url("https://example.com")

        test("tap on a paragraph that owns the selection clears the scope selection") {
            val outcome =
                resolveMemoParagraphTapOutcome(
                    link = null,
                    paragraphHasSelection = true,
                    scopeHasSelection = true,
                )

            outcome shouldBe MemoParagraphTapOutcome.ClearSelection
        }

        test("tap on a paragraph not in the selection still clears the scope when scope holds a selection") {
            val outcome =
                resolveMemoParagraphTapOutcome(
                    link = null,
                    paragraphHasSelection = false,
                    scopeHasSelection = true,
                )

            outcome shouldBe MemoParagraphTapOutcome.ClearSelection
        }

        test("tap with no selection and no link invokes the body click") {
            val outcome =
                resolveMemoParagraphTapOutcome(
                    link = null,
                    paragraphHasSelection = false,
                    scopeHasSelection = false,
                )

            outcome shouldBe MemoParagraphTapOutcome.InvokeBodyClick
        }

        test("tap on a link with no active selection opens the link") {
            val outcome =
                resolveMemoParagraphTapOutcome(
                    link = link,
                    paragraphHasSelection = false,
                    scopeHasSelection = false,
                )

            outcome shouldBe MemoParagraphTapOutcome.OpenLink(link)
        }

        test("tap on a link is suppressed while any selection is active so users can dismiss first") {
            val outcomeLocal =
                resolveMemoParagraphTapOutcome(
                    link = link,
                    paragraphHasSelection = true,
                    scopeHasSelection = true,
                )
            val outcomeOtherBlock =
                resolveMemoParagraphTapOutcome(
                    link = link,
                    paragraphHasSelection = false,
                    scopeHasSelection = true,
                )

            outcomeLocal shouldBe MemoParagraphTapOutcome.ClearSelection
            outcomeOtherBlock shouldBe MemoParagraphTapOutcome.ClearSelection
        }
    }
}
