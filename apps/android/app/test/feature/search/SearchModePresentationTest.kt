package com.lomo.app.feature.search

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class SearchModePresentationTest : AppFunSpec() {
    init {
        test("given SearchScreen entered without IME then capsule is hidden") {
            isSearchModeCapsuleVisible(
                isBarsVisible = true,
                isImeVisible = false,
                hasQueryText = false,
            ) shouldBe false
        }

        test("given input field active with IME showing and empty query then capsule is visible") {
            isSearchModeCapsuleVisible(
                isBarsVisible = true,
                isImeVisible = true,
                hasQueryText = false,
            ) shouldBe true
        }

        test("given user typed query text then capsule is hidden") {
            isSearchModeCapsuleVisible(
                isBarsVisible = true,
                isImeVisible = true,
                hasQueryText = true,
            ) shouldBe false
        }

        test("given bars scrolled away then capsule is hidden") {
            isSearchModeCapsuleVisible(
                isBarsVisible = false,
                isImeVisible = true,
                hasQueryText = false,
            ) shouldBe false
        }
    }
}
