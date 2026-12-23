package com.lomo.app.navigation

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MainForegroundEntryRoutingPolicyTest : AppFunSpec() {
    init {
        test("given main is visible when foreground entry is new then entry is delivered to main") {
            val state =
                MainForegroundEntryRoutingPolicy.resolve(
                    foregroundEntryId = 7L,
                    evaluatedForegroundEntryId = 6L,
                    currentMainForegroundEntryId = 0L,
                    hasVisibleDestination = true,
                    isMainVisible = true,
                    suppressForegroundAutoInput = false,
                )

            state shouldBe
                MainForegroundEntryRoutingPolicy.State(
                    evaluatedForegroundEntryId = 7L,
                    mainForegroundEntryId = 7L,
                )
        }

        test("given delivered entry when navigating away and back to main then entry is not replayed") {
            val awayState =
                MainForegroundEntryRoutingPolicy.resolve(
                    foregroundEntryId = 7L,
                    evaluatedForegroundEntryId = 7L,
                    currentMainForegroundEntryId = 7L,
                    hasVisibleDestination = true,
                    isMainVisible = false,
                    suppressForegroundAutoInput = false,
                )
            val returnedState =
                MainForegroundEntryRoutingPolicy.resolve(
                    foregroundEntryId = 7L,
                    evaluatedForegroundEntryId = awayState.evaluatedForegroundEntryId,
                    currentMainForegroundEntryId = awayState.mainForegroundEntryId,
                    hasVisibleDestination = true,
                    isMainVisible = true,
                    suppressForegroundAutoInput = false,
                )

            awayState shouldBe
                MainForegroundEntryRoutingPolicy.State(
                    evaluatedForegroundEntryId = 7L,
                    mainForegroundEntryId = 0L,
                )
            returnedState shouldBe
                MainForegroundEntryRoutingPolicy.State(
                    evaluatedForegroundEntryId = 7L,
                    mainForegroundEntryId = 0L,
                )
        }

        test("given non main is visible when foreground entry is new then later main return does not deliver it") {
            val foregroundOnSettingsState =
                MainForegroundEntryRoutingPolicy.resolve(
                    foregroundEntryId = 8L,
                    evaluatedForegroundEntryId = 7L,
                    currentMainForegroundEntryId = 0L,
                    hasVisibleDestination = true,
                    isMainVisible = false,
                    suppressForegroundAutoInput = false,
                )
            val returnedState =
                MainForegroundEntryRoutingPolicy.resolve(
                    foregroundEntryId = 8L,
                    evaluatedForegroundEntryId = foregroundOnSettingsState.evaluatedForegroundEntryId,
                    currentMainForegroundEntryId = foregroundOnSettingsState.mainForegroundEntryId,
                    hasVisibleDestination = true,
                    isMainVisible = true,
                    suppressForegroundAutoInput = false,
                )

            foregroundOnSettingsState shouldBe
                MainForegroundEntryRoutingPolicy.State(
                    evaluatedForegroundEntryId = 8L,
                    mainForegroundEntryId = 0L,
                )
            returnedState shouldBe
                MainForegroundEntryRoutingPolicy.State(
                    evaluatedForegroundEntryId = 8L,
                    mainForegroundEntryId = 0L,
                )
        }

        test("given explicit entry suppresses auto input when foreground is on main then entry is evaluated only") {
            val state =
                MainForegroundEntryRoutingPolicy.resolve(
                    foregroundEntryId = 9L,
                    evaluatedForegroundEntryId = 8L,
                    currentMainForegroundEntryId = 0L,
                    hasVisibleDestination = true,
                    isMainVisible = true,
                    suppressForegroundAutoInput = true,
                )

            state shouldBe
                MainForegroundEntryRoutingPolicy.State(
                    evaluatedForegroundEntryId = 9L,
                    mainForegroundEntryId = 0L,
                )
        }
    }
}
