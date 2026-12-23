package com.lomo.ui.component.navigation

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest

class PredictiveBackGestureTest : UiComponentsFunSpec() {
    init {
        test("given a completed gesture when collecting progress then navigation commits after the preview") {
            runTest {
                val observed = mutableListOf<Float>()
                var destination = "editor"
                flowOf(0f, 0.4f, 1f)
                    .predictiveBackProgress(onCancel = { error("Completed gesture must not cancel") })
                    .collect {
                        observed += it
                        destination shouldBe "editor"
                    }
                destination = "list"
                observed shouldBe listOf(0f, 0.4f, 1f)
                destination shouldBe "list"
            }
        }
        test("given a cancelled gesture when collecting stops then the preview restores without navigating") {
            runTest {
                var preview = 0f
                var destination = "editor"
                shouldThrow<CancellationException> {
                    flow {
                        emit(0.6f)
                        throw CancellationException("gesture cancelled")
                    }.predictiveBackProgress(onCancel = { preview = 0f })
                        .collect { preview = it }
                    destination = "list"
                }
                preview shouldBe 0f
                destination shouldBe "editor"
            }
        }
        test("given invalid upstream progress when collecting then no navigation occurs") {
            runTest {
                listOf(Float.NaN, -0.1f, 1.1f).forEach { invalid ->
                    var destination = "editor"
                    shouldThrow<IllegalArgumentException> {
                        flowOf(invalid)
                            .predictiveBackProgress(onCancel = { error("Invalid input is not gesture cancellation") })
                            .collect { error("Invalid progress must not reach the surface") }
                        destination = "list"
                    }
                    destination shouldBe "editor"
                }
            }
        }
    }
}
