package com.lomo.ui.component.image

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class RetainedAsyncImageSourcePolicyTest : UiComponentsFunSpec() {
    init {
        test("success state always draws the current painter") {
            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Success,
                hasRetainedSuccess = false,
            ) shouldBe RetainedAsyncImageSource.Current

            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Success,
                hasRetainedSuccess = true,
            ) shouldBe RetainedAsyncImageSource.Current
        }

        test("loading state with a retained success draws the retained painter") {
            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Loading,
                hasRetainedSuccess = true,
            ) shouldBe RetainedAsyncImageSource.Retained
        }

        test("loading state without a retained success draws the current painter") {
            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Loading,
                hasRetainedSuccess = false,
            ) shouldBe RetainedAsyncImageSource.Current
        }

        test("empty state prefers retained success when available") {
            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Empty,
                hasRetainedSuccess = true,
            ) shouldBe RetainedAsyncImageSource.Retained

            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Empty,
                hasRetainedSuccess = false,
            ) shouldBe RetainedAsyncImageSource.Current
        }

        test("error state prefers retained success to avoid a blank frame") {
            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Error,
                hasRetainedSuccess = true,
            ) shouldBe RetainedAsyncImageSource.Retained

            resolveRetainedAsyncImageSource(
                loadState = RetainedAsyncImageLoadState.Error,
                hasRetainedSuccess = false,
            ) shouldBe RetainedAsyncImageSource.Current
        }
    }
}
