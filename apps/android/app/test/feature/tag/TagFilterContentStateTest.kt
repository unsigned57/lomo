package com.lomo.app.feature.tag

import androidx.paging.LoadState
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class TagFilterContentStateTest : AppFunSpec() {
    init {
        test("given an initial refresh in progress then loading is shown") {
            resolveTagFilterContentState(0, LoadState.Loading) shouldBe TagFilterContentState.Loading
        }

        test("given an initial refresh failure then the error state is shown") {
            resolveTagFilterContentState(0, LoadState.Error(IllegalStateException("query failed"))) shouldBe
                TagFilterContentState.Error
        }

        test("given a completed empty refresh then the empty state is shown") {
            resolveTagFilterContentState(0, LoadState.NotLoading(endOfPaginationReached = true)) shouldBe
                TagFilterContentState.Empty
        }

        test("given an unresolved not-loading refresh then loading remains visible") {
            resolveTagFilterContentState(0, LoadState.NotLoading(endOfPaginationReached = false)) shouldBe
                TagFilterContentState.Loading
        }

        test("given loaded items then the list is shown") {
            resolveTagFilterContentState(1, LoadState.NotLoading(endOfPaginationReached = false)) shouldBe
                TagFilterContentState.List
        }
    }
}
