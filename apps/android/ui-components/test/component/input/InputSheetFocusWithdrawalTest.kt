package com.lomo.ui.component.input

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.SoftwareKeyboardController
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class InputSheetFocusWithdrawalTest : UiComponentsFunSpec() {
    init {
        test("given pending focus when send withdraws before the next frame then keyboard stays hidden") {
            runTest {
                val frames = BroadcastFrameClock()
                val events = mutableListOf<String>()
                val focus = mockk<FocusRequester>()
                every { focus.requestFocus(any()) } returns true
                val keyboard = mockk<SoftwareKeyboardController>()
                every { keyboard.show() } answers { events += "show" }
                val session = InputSheetSessionState("draft").apply { isSheetVisible = true }
                val request = launch(frames) {
                    requestEditorFocusAndKeyboard(focus, keyboard) {
                        session.isSheetVisible && !session.isDismissing
                    }
                }
                runCurrent()
                submitInputSheetContent(session, "draft", "draft", "draft", this, {}, { true }) shouldBe true
                frames.sendFrame(1L)
                runCurrent()
                events shouldBe emptyList()
                request.isCompleted shouldBe true
            }
        }
        test("given active editor when focus succeeds then keyboard shows once without repeated requests") {
            runTest {
                val frames = BroadcastFrameClock()
                val events = mutableListOf<String>()
                val focus = mockk<FocusRequester>()
                every { focus.requestFocus(any()) } returns true
                val keyboard = mockk<SoftwareKeyboardController>()
                every { keyboard.show() } answers { events += "show" }
                var shownResult: Boolean? = null
                val request = launch(frames) {
                    shownResult = requestEditorFocusAndKeyboard(focus, keyboard) { true }
                }
                runCurrent()
                frames.sendFrame(1L)
                runCurrent()
                events shouldBe listOf("show")
                shownResult shouldBe true
                request.isCompleted shouldBe true
            }
        }
    }
}
