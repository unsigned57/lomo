package com.lomo.app.feature.main

import androidx.paging.LoadState
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class PagedMainReadyContentStateResolverTest : AppFunSpec() {
    init {
        test("resolves list shell while initial paging refresh is in progress") {
            (
                resolvePagedMainReadyContentState(
                    itemCount = 0,
                    refreshState = LoadState.Loading,
                    hasActiveExits = false,
                )
                ) shouldBe (MainReadyContentState.List)
        }

        test("resolves empty when refresh completed without any items") {
            (
                resolvePagedMainReadyContentState(
                    itemCount = 0,
                    refreshState = LoadState.NotLoading(endOfPaginationReached = true),
                    hasActiveExits = false,
                )
                ) shouldBe (MainReadyContentState.Empty)
        }

        test("resolves list shell for unloaded not-loading refresh that has not reached pagination end") {
            (
                resolvePagedMainReadyContentState(
                    itemCount = 0,
                    refreshState = LoadState.NotLoading(endOfPaginationReached = false),
                    hasActiveExits = false,
                )
                ) shouldBe (MainReadyContentState.List)
        }

        test("resolves list when at least one item is loaded") {
            (
                resolvePagedMainReadyContentState(
                    itemCount = 1,
                    refreshState = LoadState.NotLoading(endOfPaginationReached = false),
                    hasActiveExits = false,
                )
                ) shouldBe (MainReadyContentState.List)
        }

        test("resolves error when initial refresh fails without items") {
            resolvePagedMainReadyContentState(
                itemCount = 0,
                refreshState = LoadState.Error(IllegalStateException("query failed")),
                hasActiveExits = false,
            ) shouldBe MainReadyContentState.Error
        }

        test("resolves list when itemCount is 0 and refresh is completed, but active exits are running") {
            (
                resolvePagedMainReadyContentState(
                    itemCount = 0,
                    refreshState = LoadState.NotLoading(endOfPaginationReached = true),
                    hasActiveExits = true,
                )
                ) shouldBe (MainReadyContentState.List)
        }

        test("resolves state correctly across a 4-phase slow refresh deletion sequence") {
            // Phase 1: Initial list before delete
            resolvePagedMainReadyContentState(
                itemCount = 1,
                refreshState = LoadState.NotLoading(endOfPaginationReached = true),
                hasActiveExits = false,
            ) shouldBe MainReadyContentState.List

            // Phase 2: Delete starts, pager invalidates, refresh starts
            resolvePagedMainReadyContentState(
                itemCount = 0,
                refreshState = LoadState.Loading,
                hasActiveExits = true,
            ) shouldBe MainReadyContentState.List

            // Phase 3: Exit animation finishes and settles, but slow refresh is still loading
            resolvePagedMainReadyContentState(
                itemCount = 0,
                refreshState = LoadState.Loading,
                hasActiveExits = false,
            ) shouldBe MainReadyContentState.List

            // Phase 4: Slow refresh completes and shows list is indeed empty
            resolvePagedMainReadyContentState(
                itemCount = 0,
                refreshState = LoadState.NotLoading(endOfPaginationReached = true),
                hasActiveExits = false,
            ) shouldBe MainReadyContentState.Empty
        }
    }
}
