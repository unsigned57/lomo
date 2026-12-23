package com.lomo.app.feature.main

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MainScreenAppActionConsumptionPolicyTest : AppFunSpec() {
    init {
        test("focus memo is retained while paging has not exposed the target") {
            shouldConsumeAppActionAfterHandling(
                action = MainViewModel.AppAction.FocusMemo("memo-42"),
                attempt = MainScreenFocusAttempt.WaitingForPage,
            ) shouldBe false
        }

        test("focus memo is consumed after successful placement") {
            shouldConsumeAppActionAfterHandling(
                action = MainViewModel.AppAction.FocusMemo("memo-42"),
                attempt = MainScreenFocusAttempt.Placed,
            ) shouldBe true
        }

        test("focus memo is consumed when the identity is missing") {
            shouldConsumeAppActionAfterHandling(
                action = MainViewModel.AppAction.FocusMemo("memo-42"),
                attempt = MainScreenFocusAttempt.Missing,
            ) shouldBe true
        }

        test("open action is consumed after one handling attempt") {
            shouldConsumeAppActionAfterHandling(
                action = MainViewModel.AppAction.OpenMemo("memo-42"),
                attempt = null,
            ) shouldBe true
        }
    }
}
