package com.lomo.app.feature.common

import com.lomo.app.testing.AppFunSpec
import com.lomo.ui.component.common.ExitAnimationRegistry
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DeleteAnimationRunnerTest : AppFunSpec() {
    init {
        test("marks deleting on success and records mutation commit without removing registry entries") {
            runTest {
                val registry = ExitAnimationRegistry<String>()

                val result = runCatching {
                    runDeleteAnimationWithRollback(
                        itemId = "memo_1",
                        registry = registry,
                        item = "snapshot_1",
                        anchoredAfterKey = "anchor_1",
                    ) {}
                }

                result.isSuccess shouldBe true
                registry.entries.value shouldBe mapOf(
                    "memo_1" to ExitAnimationRegistry.ExitEntry(
                        item = "snapshot_1",
                        anchoredAfterKey = "anchor_1",
                        animationSettled = false,
                        mutationCommitted = true,
                        sourceAbsent = false,
                    ),
                )
            }
        }

        test("rolls back deleting marker on failure") {
            runTest {
                val registry = ExitAnimationRegistry<String>()

                val result = runCatching {
                    runDeleteAnimationWithRollback(
                        itemId = "memo_1",
                        registry = registry,
                        item = "snapshot_1",
                        anchoredAfterKey = "anchor_1",
                    ) {
                        throw IllegalStateException("delete failed")
                    }
                }

                result.isFailure shouldBe true
                registry.entries.value.isEmpty() shouldBe true
            }
        }

        test("rolls back deleting marker on cancellation") {
            runTest {
                val registry = ExitAnimationRegistry<String>()

                var cancelled = false
                try {
                    runDeleteAnimationWithRollback(
                        itemId = "memo_1",
                        registry = registry,
                        item = "snapshot_1",
                        anchoredAfterKey = "anchor_1",
                    ) {
                        throw CancellationException("cancel")
                    }
                } catch (_: CancellationException) {
                    cancelled = true
                }

                cancelled shouldBe true
                registry.entries.value.isEmpty() shouldBe true
            }
        }

        test("executes mutation immediately without internal delay") {
            runTest {
                val registry = ExitAnimationRegistry<String>()
                var mutationCalled = false

                runDeleteAnimationWithRollback(
                    itemId = "memo_1",
                    registry = registry,
                    item = "snapshot_1",
                    anchoredAfterKey = "anchor_1",
                ) {
                    mutationCalled = true
                }

                mutationCalled shouldBe true
                registry.entries.value shouldBe mapOf(
                    "memo_1" to ExitAnimationRegistry.ExitEntry(
                        item = "snapshot_1",
                        anchoredAfterKey = "anchor_1",
                        animationSettled = false,
                        mutationCommitted = true,
                        sourceAbsent = false,
                    ),
                )
            }
        }
    }
}
