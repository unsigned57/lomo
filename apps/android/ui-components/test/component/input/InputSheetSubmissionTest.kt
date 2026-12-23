package com.lomo.ui.component.input

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class InputSheetSubmissionTest : UiComponentsFunSpec() {
    init {
        test("given idle editor when send is accepted then withdrawal precedes durable submission") {
            runTest {
                val acknowledgement = CompletableDeferred<Boolean>()
                val events = mutableListOf<String>()
                val session =
                    InputSheetSessionState(initialInputText = "draft").apply {
                        isSheetVisible = true
                    }

                val accepted =
                    submitInputSheetContent(
                        sessionState = session,
                        content = "draft",
                        triggerText = "draft",
                        sourceText = "draft",
                        scope = this,
                        releaseFocus = { events += "focus" },
                        onSubmit = {
                            events += "submit"
                            acknowledgement.await()
                        },
                    )

                accepted shouldBe true
                events shouldContainExactly listOf("focus", "submit")
                session.isSubmitting shouldBe true
                session.isSheetVisible shouldBe false

                runCurrent()
                events shouldContainExactly listOf("focus", "submit")

                submitInputSheetContent(
                    sessionState = session,
                    content = "draft",
                    triggerText = "draft",
                    sourceText = "draft",
                    scope = this,
                    releaseFocus = { events += "duplicate-focus" },
                    onSubmit = {
                        events += "duplicate-submit"
                        true
                    },
                ) shouldBe false
                events shouldContainExactly listOf("focus", "submit")

                acknowledgement.complete(false)
                runCurrent()
                session.isSubmitting shouldBe false
                session.isSheetVisible shouldBe true
            }
        }

        test("given accepted submission when durable commit arrives then onCommitted fires once") {
            runTest {
                val events = mutableListOf<String>()
                val session = InputSheetSessionState(initialInputText = "draft")

                submitInputSheetContent(
                    sessionState = session,
                    content = "draft",
                    triggerText = "draft",
                    sourceText = "draft",
                    scope = this,
                    releaseFocus = {},
                    onSubmit = { true },
                    onCommitted = { events += "committed" },
                )
                runCurrent()

                events shouldContainExactly listOf("committed")
                session.isSubmitting shouldBe true
            }
        }

        test("given rejected submission when terminal result arrives then onCommitted never fires") {
            runTest {
                val events = mutableListOf<String>()
                val session =
                    InputSheetSessionState(initialInputText = "draft").apply {
                        isSheetVisible = true
                    }

                submitInputSheetContent(
                    sessionState = session,
                    content = "draft",
                    triggerText = "draft",
                    sourceText = "draft",
                    scope = this,
                    releaseFocus = {},
                    onSubmit = { false },
                    onCommitted = { events += "committed" },
                )
                runCurrent()

                events shouldContainExactly emptyList()
                session.isSubmitting shouldBe false
                session.isSheetVisible shouldBe true
            }
        }

        test("given failing submission when exception propagates then onCommitted never fires") {
            runTest {
                val events = mutableListOf<String>()
                val session =
                    InputSheetSessionState(initialInputText = "draft").apply {
                        isSheetVisible = true
                    }
                val failureScope =
                    kotlinx.coroutines.CoroutineScope(
                        coroutineContext +
                            kotlinx.coroutines.SupervisorJob() +
                            kotlinx.coroutines.CoroutineExceptionHandler { _, _ ->
                                events += "failure"
                            },
                    )

                submitInputSheetContent(
                    sessionState = session,
                    content = "draft",
                    triggerText = "draft",
                    sourceText = "draft",
                    scope = failureScope,
                    releaseFocus = {},
                    onSubmit = { throw IllegalStateException("write failed") },
                    onCommitted = { events += "committed" },
                )
                runCurrent()

                events shouldContainExactly listOf("failure")
                session.isSubmitting shouldBe false
                session.isSheetVisible shouldBe true
            }
        }
    }
}
