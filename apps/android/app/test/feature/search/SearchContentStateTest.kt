package com.lomo.app.feature.search

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class SearchContentStateTest : AppFunSpec() {
    init {
        test("given an empty query when state resolves then it is EmptyInitial") {
            val state = resolveSearchContentState(query = "", showLoading = false, hasResults = false)

            state shouldBe SearchContentState.EmptyInitial
        }

        test("given a whitespace-only query when state resolves then it is EmptyInitial") {
            val state = resolveSearchContentState(query = "   ", showLoading = false, hasResults = false)

            state shouldBe SearchContentState.EmptyInitial
        }

        test("given an empty query with loading and results when state resolves then EmptyInitial still wins") {
            val state = resolveSearchContentState(query = "", showLoading = true, hasResults = true)

            state shouldBe SearchContentState.EmptyInitial
        }

        test("given a non-empty query and loading flag when state resolves then it is Loading") {
            val state = resolveSearchContentState(query = "hello", showLoading = true, hasResults = false)

            state shouldBe SearchContentState.Loading
        }

        test("given a non-empty query no loading and empty results when state resolves then it is NoResults") {
            val state = resolveSearchContentState(query = "hello", showLoading = false, hasResults = false)

            state shouldBe SearchContentState.NoResults
        }

        test("given a non-empty query no loading and non-empty results when state resolves then it is Results") {
            val state = resolveSearchContentState(query = "hello", showLoading = false, hasResults = true)

            state shouldBe SearchContentState.Results
        }

        test(
            "given a non-empty query no loading empty results but has active exits when state resolves then it is Results",
        ) {
            val state = resolveSearchContentState(
                query = "hello",
                showLoading = false,
                hasResults = false,
                hasActiveExits = true,
            )

            state shouldBe SearchContentState.Results
        }
    }
}
