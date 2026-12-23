package com.lomo.ui.component.input

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe

class InputEditorChromeStateTest : UiComponentsFunSpec() {
    init {
        test("given an empty compact card with a hint when chrome resolves then the hint shows and editing is live") {
            val chrome = resolveInputEditorChrome(
                false,
                InputEditorDisplayMode.Edit,
                inputText = "",
                hintText = "Write something long",
            )

            assertSoftly {
                chrome.hintAlpha(expansion = 0f) shouldBe 1f
                chrome.previewToggleInteractive shouldBe false
                chrome.formattingInteractive shouldBe true
                chrome.editorAcceptsFocus shouldBe true
            }
        }

        test("given an empty long-form editor when chrome resolves then the preview switch and formatting are live") {
            val chrome = resolveInputEditorChrome(
                true,
                InputEditorDisplayMode.Edit,
                inputText = "",
                hintText = "Write something long",
            )

            assertSoftly {
                chrome.hintAlpha(expansion = 1f) shouldBe 0f
                chrome.previewToggleInteractive shouldBe true
                chrome.formattingInteractive shouldBe true
                chrome.editorAcceptsFocus shouldBe true
            }
        }

        test("given the long-form preview when chrome resolves then formatting and focus are withdrawn") {
            val chrome = resolveInputEditorChrome(
                true,
                InputEditorDisplayMode.Preview,
                inputText = "",
                hintText = "Write something long",
            )

            assertSoftly {
                chrome.hintAlpha(expansion = 1f) shouldBe 0f
                chrome.previewToggleInteractive shouldBe true
                chrome.formattingInteractive shouldBe false
                chrome.editorAcceptsFocus shouldBe false
            }
        }

        test("given a compact card asked for preview when chrome resolves then it still edits") {
            val chrome = resolveInputEditorChrome(
                false,
                InputEditorDisplayMode.Preview,
                inputText = "draft",
                hintText = "",
            )

            assertSoftly {
                chrome.displayMode shouldBe InputEditorDisplayMode.Edit
                chrome.formattingInteractive shouldBe true
                chrome.editorAcceptsFocus shouldBe true
            }
        }

        test("given an empty draft expanding when the hint alpha resolves then it fades out and stays legal") {
            val chrome = resolveInputEditorChrome(
                true,
                InputEditorDisplayMode.Edit,
                inputText = "",
                hintText = "Write something long",
            )

            assertSoftly {
                chrome.hintAlpha(expansion = 0f) shouldBe 1f
                chrome.hintAlpha(expansion = 0.25f) shouldBe 0.75f
                chrome.hintAlpha(expansion = 1.002f) shouldBe 0f
                chrome.hintAlpha(expansion = -0.002f) shouldBe 1f
            }
        }
    }
}
