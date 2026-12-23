package com.lomo.app.widget

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeWorkspaceMutationLease
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.MemoTask
import com.lomo.domain.model.MemoTaskTarget
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class WidgetTaskTogglePolicyTest : AppFunSpec() {
    init {
        test("unlocked admitted mount with live matching task executes toggle and returns Toggled") {
            runTest {
                var toggledArgs: Pair<MemoTask, Boolean>? = null
                val liveTask = widgetTask("memo-7", 3, false, "Buy filters", "2026-11-14.md")

                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-7", 3, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { false },
                        admitsWrites = { true },
                        listTasks = { listOf(liveTask) },
                        toggleTask = { task, done -> toggledArgs = task to done },
                    )

                outcome shouldBe WidgetTaskToggleOutcome.Toggled
                toggledArgs shouldBe (liveTask to true)
            }
        }

        test("locked session blocks write and falls back to opening the owning memo") {
            runTest {
                var listed = false
                var toggled = false

                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-7", 3, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { true },
                        admitsWrites = { true },
                        listTasks = {
                            listed = true
                            emptyList()
                        },
                        toggleTask = { _, _ -> toggled = true },
                    )

                outcome shouldBe WidgetTaskToggleOutcome.OpenMemoFallback("memo-7")
                listed shouldBe false
                toggled shouldBe false
            }
        }

        test("unmounted workspace returns OpenMemoFallback without suspending on listTasks") {
            runTest {
                var listed = false
                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-7", 3, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { false },
                        admitsWrites = { false },
                        listTasks = {
                            listed = true
                            emptyList()
                        },
                        toggleTask = { _, _ -> error("must not toggle when unmounted") },
                    )

                outcome shouldBe WidgetTaskToggleOutcome.OpenMemoFallback("memo-7")
                listed shouldBe false
            }
        }

        test("stale task line index prevents mutating another task and falls back to memo") {
            runTest {
                var toggled = false
                val shiftedTask = widgetTask("memo-7", 4, false, "Buy filters", "2026-11-14.md")

                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-7", 3, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { false },
                        admitsWrites = { true },
                        listTasks = { listOf(shiftedTask) },
                        toggleTask = { _, _ -> toggled = true },
                    )

                outcome shouldBe WidgetTaskToggleOutcome.OpenMemoFallback("memo-7")
                toggled shouldBe false
            }
        }

        test("an old checkbox opens the memo when a different task now occupies the same line") {
            runTest {
                val live = widgetTask("memo-7", 3, false, "Pay rent", "2026-11-14.md")
                val old = listOf(
                    WidgetTaskKey("memo-7", 3, 1L, "older-source"),
                    WidgetTaskKey("memo-7", 3, 2L, "sample-source"),
                )
                for (key in old) {
                    val result = executeWidgetTaskToggle(
                        key = key,
                        targetDone = true,
                        isLocked = { false },
                        admitsWrites = { true },
                        listTasks = { listOf(live) },
                        toggleTask = { _, _ -> error("stale widget changed the replacement task") },
                    )
                    result shouldBe WidgetTaskToggleOutcome.OpenMemoFallback("memo-7")
                }
            }
        }

        test("cold background toggle settles Opening mount before checking admission and executes toggleTask") {
            runTest {
                var mounted = false
                var ensured = 0
                var toggledArgs: Pair<MemoTask, Boolean>? = null
                val liveTask = widgetTask("memo-9", 1, false, "Cold task", "2026-11-14.md")

                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-9", 1, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { false },
                        ensureMountReady = {
                            ensured += 1
                            mounted = true
                        },
                        admitsWrites = { mounted },
                        listTasks = { listOf(liveTask) },
                        toggleTask = { task, done -> toggledArgs = task to done },
                    )

                ensured shouldBe 1
                outcome shouldBe WidgetTaskToggleOutcome.Toggled
                toggledArgs shouldBe (liveTask to true)
            }
        }

        test("cold restore waits past Ready Revalidating until Verified write lease opens") {
            runTest {
                val engineReadiness = FakeEngineReadinessRepository(initial = EngineReadiness.Opening)
                engineReadiness.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                val writeLease = FakeWorkspaceMutationLease(engineReadiness)
                val liveTask = widgetTask("memo-12", 2, false, "Revalidated task", "2026-11-15.md")
                var toggledArgs: Pair<MemoTask, Boolean>? = null

                val lifecycle =
                    launch {
                        delay(20)
                        // Cold restore first publishes read-only retained projection.
                        engineReadiness.publishProjectionFreshness(ProjectionFreshness.Revalidating(0uL))
                        engineReadiness.publish(EngineReadiness.Ready)
                        delay(40)
                        // Revalidation completes and admits writes.
                        engineReadiness.publishProjectionFreshness(ProjectionFreshness.Verified(0uL))
                    }

                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-12", 2, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { false },
                        ensureMountReady = {
                            awaitWidgetMountWritable(
                                engineReadiness = engineReadiness,
                                writeLease = writeLease,
                                timeoutMs = 2_000L,
                            )
                        },
                        admitsWrites = {
                            engineReadiness.mount.value.admitsProjectionWrites && writeLease.isWritable()
                        },
                        listTasks = { listOf(liveTask) },
                        toggleTask = { task, done ->
                            writeLease.withWrite {
                                toggledArgs = task to done
                            }
                        },
                    )
                lifecycle.join()

                outcome shouldBe WidgetTaskToggleOutcome.Toggled
                toggledArgs shouldBe (liveTask to true)
            }
        }

        test("awaitWidgetMountWritable exits promptly when readiness settles in ReadOnlyRecovery") {
            runTest {
                val engineReadiness = FakeEngineReadinessRepository(initial = EngineReadiness.Opening)
                engineReadiness.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                val writeLease = FakeWorkspaceMutationLease(engineReadiness)
                val liveTask = widgetTask("memo-13", 0, false, "Recovery task", "2026-11-15.md")
                var listed = false

                val lifecycle =
                    launch {
                        delay(15)
                        engineReadiness.clearAuthority()
                        engineReadiness.publish(
                            EngineReadiness.ReadOnlyRecovery(
                                category = EngineFailureCategory.CORRUPTION,
                                code = "workspace_locked",
                                retryDisposition = EngineRetryDisposition.NEVER,
                                diagnostic = "locked",
                            ),
                        )
                    }

                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-13", 0, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { false },
                        ensureMountReady = {
                            awaitWidgetMountWritable(
                                engineReadiness = engineReadiness,
                                writeLease = writeLease,
                                timeoutMs = 10_000L,
                            )
                        },
                        admitsWrites = {
                            engineReadiness.mount.value.admitsProjectionWrites && writeLease.isWritable()
                        },
                        listTasks = {
                            listed = true
                            listOf(liveTask)
                        },
                        toggleTask = { _, _ -> error("must not write in recovery") },
                    )
                lifecycle.join()

                listed shouldBe false
                outcome shouldBe WidgetTaskToggleOutcome.OpenMemoFallback("memo-13")
            }
        }

        test("stuck Revalidating mount falls back cleanly after bounded timeout without invoking toggleTask") {
            runTest {
                val engineReadiness = FakeEngineReadinessRepository(initial = EngineReadiness.Ready)
                engineReadiness.publishProjectionFreshness(ProjectionFreshness.Revalidating(0uL))
                val writeLease = FakeWorkspaceMutationLease(engineReadiness)
                val liveTask = widgetTask("memo-14", 0, false, "Stuck revalidating", "2026-11-15.md")
                var listed = false

                val outcome =
                    executeWidgetTaskToggle(
                        key = WidgetTaskKey("memo-14", 0, 1L, "sample-source"),
                        targetDone = true,
                        isLocked = { false },
                        ensureMountReady = {
                            awaitWidgetMountWritable(
                                engineReadiness = engineReadiness,
                                writeLease = writeLease,
                                timeoutMs = 40L,
                            )
                        },
                        admitsWrites = {
                            engineReadiness.mount.value.admitsProjectionWrites && writeLease.isWritable()
                        },
                        listTasks = {
                            listed = true
                            listOf(liveTask)
                        },
                        toggleTask = { _, _ -> error("must not toggle before Verified") },
                    )

                listed shouldBe false
                outcome shouldBe WidgetTaskToggleOutcome.OpenMemoFallback("memo-14")
            }
        }
    }
}

internal fun widgetTask(id: String, line: Int, done: Boolean, text: String, source: String): MemoTask =
    MemoTask(MemoTaskTarget(id, 1L, "sample-source", MarkdownSourceSpan(2uL, 5uL)), line, done, text, source)
