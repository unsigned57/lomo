package com.lomo.ui.component.common

import kotlinx.coroutines.Job

internal fun interface ScrollRequest {
    fun cancel()
}

internal class ScrollRequestDispatcher<T>(private val launchRequest: (T) -> ScrollRequest) {
    private var activeRequest: ScrollRequest? = null

    fun dispatch(target: T) {
        activeRequest?.cancel()
        activeRequest = launchRequest(target)
    }

    fun cancelActiveRequest() {
        activeRequest?.cancel()
        activeRequest = null
    }
}

internal class CoroutineScrollRequest(private val job: Job) : ScrollRequest {
    override fun cancel() {
        job.cancel()
    }
}
