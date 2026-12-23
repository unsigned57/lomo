package com.lomo.app

import androidx.lifecycle.Lifecycle
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class ForegroundEntryPolicyTest : AppFunSpec() {
    init {
        test("return from system capture consumes just the camera resume") {
            val paused = ForegroundEntryPolicy.State(entryId = 7L, ignoreNextResume = false)
            val returning = ForegroundEntryPolicy.cameraResult(paused)
            val resumed = ForegroundEntryPolicy.applyLifecycleEvent(returning, Lifecycle.Event.ON_RESUME)
            resumed shouldBe paused
            val background = ForegroundEntryPolicy.applyLifecycleEvent(resumed, Lifecycle.Event.ON_PAUSE)
            ForegroundEntryPolicy.applyLifecycleEvent(background, Lifecycle.Event.ON_RESUME).entryId shouldBe 8L
        }

        test("given activity already resumed when initialized then cold start entry is available once") {
            val initialState = ForegroundEntryPolicy.initialState(Lifecycle.State.RESUMED)
            val afterSynchronizedResume =
                ForegroundEntryPolicy.applyLifecycleEvent(
                    state = initialState,
                    event = Lifecycle.Event.ON_RESUME,
                )

            initialState shouldBe ForegroundEntryPolicy.State(entryId = 1L, ignoreNextResume = true)
            afterSynchronizedResume shouldBe ForegroundEntryPolicy.State(entryId = 1L, ignoreNextResume = false)
        }

        test("given activity is not resumed when initialized then first resume emits first entry") {
            val state =
                ForegroundEntryPolicy.applyLifecycleEvent(
                    state = ForegroundEntryPolicy.initialState(Lifecycle.State.STARTED),
                    event = Lifecycle.Event.ON_RESUME,
                )

            state shouldBe ForegroundEntryPolicy.State(entryId = 1L, ignoreNextResume = false)
        }

        test("given activity paused after cold start when resumed again then next foreground entry is emitted") {
            val resumedState =
                ForegroundEntryPolicy.applyLifecycleEvent(
                    state = ForegroundEntryPolicy.initialState(Lifecycle.State.RESUMED),
                    event = Lifecycle.Event.ON_RESUME,
                )
            val pausedState =
                ForegroundEntryPolicy.applyLifecycleEvent(
                    state = resumedState,
                    event = Lifecycle.Event.ON_PAUSE,
                )
            val foregroundState =
                ForegroundEntryPolicy.applyLifecycleEvent(
                    state = pausedState,
                    event = Lifecycle.Event.ON_RESUME,
                )

            foregroundState shouldBe ForegroundEntryPolicy.State(entryId = 2L, ignoreNextResume = false)
        }

        test("given non resume events when state updates then foreground entry id stays stable") {
            val initialState = ForegroundEntryPolicy.initialState(Lifecycle.State.CREATED)
            val startedState =
                ForegroundEntryPolicy.applyLifecycleEvent(
                    state = initialState,
                    event = Lifecycle.Event.ON_START,
                )
            val stoppedState =
                ForegroundEntryPolicy.applyLifecycleEvent(
                    state = startedState,
                    event = Lifecycle.Event.ON_STOP,
                )

            stoppedState shouldBe ForegroundEntryPolicy.State(entryId = 0L, ignoreNextResume = false)
        }
    }
}
