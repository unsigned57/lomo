package com.lomo.ui.component.input

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class InputSheetFocusStabilityTest : UiComponentsFunSpec() {
    init {
        test(
            "given visible sheet when fresh focus token arrives then focus is accepted immediately without settle wait",
        ) {
            val shouldFocus =
                shouldRequestInputSheetEditorFocus(
                    isSheetVisible = true,
                    editorAcceptsFocus = true,
                    isRecording = false,
                    isDismissing = false,
                    focusRequestToken = 2L,
                    lastHandledFocusRequestToken = 1L,
                )

            shouldFocus shouldBe true
        }

        test(
            "given fresh InputSheetSessionState then sheet starts visible for concurrent frame-0 enter and IME launch",
        ) {
            InputSheetSessionState(initialInputText = "").isSheetVisible shouldBe true
        }

        test("given already handled focus token when checked then duplicate focus request is suppressed") {
            val shouldFocus =
                shouldRequestInputSheetEditorFocus(
                    isSheetVisible = true,
                    editorAcceptsFocus = true,
                    isRecording = false,
                    isDismissing = false,
                    focusRequestToken = 2L,
                    lastHandledFocusRequestToken = 2L,
                )

            shouldFocus shouldBe false
        }

        test("given invisible or dismissing sheet when checked then focus request is rejected") {
            shouldRequestInputSheetEditorFocus(
                isSheetVisible = false,
                editorAcceptsFocus = true,
                isRecording = false,
                isDismissing = false,
                focusRequestToken = 2L,
                lastHandledFocusRequestToken = 1L,
            ) shouldBe false

            shouldRequestInputSheetEditorFocus(
                isSheetVisible = true,
                editorAcceptsFocus = true,
                isRecording = false,
                isDismissing = true,
                focusRequestToken = 2L,
                lastHandledFocusRequestToken = 1L,
            ) shouldBe false
        }

        test("given a long-form preview when a fresh focus token arrives then focus is refused") {
            shouldRequestInputSheetEditorFocus(
                isSheetVisible = true,
                editorAcceptsFocus = false,
                isRecording = false,
                isDismissing = false,
                focusRequestToken = 3L,
                lastHandledFocusRequestToken = 2L,
            ) shouldBe false
        }
    }
}
