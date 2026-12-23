package com.lomo.app.feature.main

import androidx.compose.animation.core.snap
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.runtime.MonotonicFrameClock
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
class MemoListPullToRefreshStateTest : AppFunSpec() {
    init {
        test("given a refreshing indicator when a reverse scroll snaps its held distance then content stays at rest") {
            runTest {
                withContext(ImmediateFrameClock) {
                    val indicator = IndicatorState()
                    var refreshing = false
                    val state = MemoListPullToRefreshState(indicator, snap(), isRefreshing = { refreshing })
                    state.snapTo(1.3f)
                    refreshing = true
                    state.animateToThreshold()
                    state.snapTo(1f)
                    state.distanceFraction shouldBe 1f
                    state.contentDistanceFraction shouldBe 0f
                    state.snapTo(1.1f)
                    state.contentDistanceFraction shouldBe 0f
                    refreshing = false
                    state.animateToHidden()
                    state.snapTo(0.4f)
                    state.contentDistanceFraction shouldBe 0.4f
                }
            }
        }
        test("given a pull released below threshold then both surfaces return to rest") {
            runTest {
                withContext(ImmediateFrameClock) {
                    val indicator = IndicatorState()
                    val state = MemoListPullToRefreshState(indicator, snap(), isRefreshing = { false })
                    state.snapTo(0.6f)
                    state.contentDistanceFraction shouldBe 0.6f
                    state.distanceFraction shouldBe 0.6f
                    state.animateToHidden()
                    state.contentDistanceFraction shouldBe 0f
                    state.distanceFraction shouldBe 0f
                }
            }
        }
        test(
            "given a refresh when released then cards return while indicator stays visible and the next pull follows",
        ) {
            runTest {
                withContext(ImmediateFrameClock) {
                    val indicator = IndicatorState()
                    var refreshing = false
                    val state = MemoListPullToRefreshState(indicator, snap(), isRefreshing = { refreshing })
                    state.snapTo(1.3f)
                    refreshing = true
                    state.animateToThreshold()
                    state.contentDistanceFraction shouldBe 0f
                    state.distanceFraction shouldBe 1f
                    refreshing = false
                    state.animateToHidden()
                    state.snapTo(0.4f)
                    state.contentDistanceFraction shouldBe 0.4f
                    state.distanceFraction shouldBe 0.4f
                }
            }
        }
    }
}

private object ImmediateFrameClock : MonotonicFrameClock {
    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(0L)
}

@OptIn(ExperimentalMaterial3Api::class)
private class IndicatorState : PullToRefreshState {
    override val isAnimating: Boolean = false
    override var distanceFraction: Float = 0f
        private set
    override suspend fun snapTo(targetValue: Float) {
        distanceFraction = targetValue
    }
    override suspend fun animateToThreshold() {
        distanceFraction = 1f
    }
    override suspend fun animateToHidden() {
        distanceFraction = 0f
    }
}
