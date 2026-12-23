package com.lomo.ui.component.common

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class DraggableScrollbarScrollRequestDispatcherTest : UiComponentsFunSpec() {
    init {
        test("dispatch cancels the previous in-flight request before launching the latest target") {
            val launchedRequests = mutableListOf<RecordingScrollRequest<Int>>()
            val dispatcher =
                ScrollRequestDispatcher<Int> { target ->
                    RecordingScrollRequest(target).also(launchedRequests::add)
                }

            dispatcher.dispatch(10)
            dispatcher.dispatch(40)

            launchedRequests.map { it.target } shouldBe listOf(10, 40)
            launchedRequests.first().isCancelled shouldBe true
            launchedRequests.last().isCancelled shouldBe false
        }

        test("cancel active request cancels the newest launched target") {
            val launchedRequests = mutableListOf<RecordingScrollRequest<Int>>()
            val dispatcher =
                ScrollRequestDispatcher<Int> { target ->
                    RecordingScrollRequest(target).also(launchedRequests::add)
                }

            dispatcher.dispatch(3)
            dispatcher.dispatch(6)
            dispatcher.cancelActiveRequest()

            launchedRequests[0].isCancelled shouldBe true
            launchedRequests[1].isCancelled shouldBe true
        }
    }

    private class RecordingScrollRequest<T>(val target: T) : ScrollRequest {
        var isCancelled: Boolean = false
            private set

        override fun cancel() {
            isCancelled = true
        }
    }
}
