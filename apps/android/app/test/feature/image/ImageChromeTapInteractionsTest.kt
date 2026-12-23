package com.lomo.app.feature.image

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.geometry.Offset
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ImageChromeTapInteractionsTest : AppFunSpec() {
    init {
        test("given a tap then release toggles immediately and a nearby second tap belongs to zoom") {
            runTest(StandardTestDispatcher(TestCoroutineScheduler())) {
                val source = MutableInteractionSource()
                var taps = 0
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    collectImageChromeTaps(source, 300L, 500L, 48f, { testScheduler.currentTime }) { taps++ }
                }
                val first = PressInteraction.Press(Offset.Zero)
                source.emit(first)
                source.emit(PressInteraction.Release(first))
                taps shouldBe 1
                testScheduler.currentTime shouldBe 0L
                testScheduler.advanceTimeBy(80L)
                val second = PressInteraction.Press(Offset(2f, 2f))
                source.emit(second)
                source.emit(PressInteraction.Release(second))
                taps shouldBe 1
                testScheduler.advanceTimeBy(301L)
                val third = PressInteraction.Press(Offset.Zero)
                source.emit(third)
                source.emit(PressInteraction.Release(third))
                taps shouldBe 2
                val distant = PressInteraction.Press(Offset(200f, 200f))
                source.emit(distant)
                source.emit(PressInteraction.Release(distant))
                taps shouldBe 3
            }
        }
        test("given a cancelled gesture or long press then no chrome toggle occurs") {
            runTest(StandardTestDispatcher(TestCoroutineScheduler())) {
                val source = MutableInteractionSource()
                var taps = 0
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    collectImageChromeTaps(source, 300L, 500L, 48f, { testScheduler.currentTime }) { taps++ }
                }
                val drag = PressInteraction.Press(Offset.Zero)
                source.emit(drag)
                source.emit(PressInteraction.Cancel(drag))
                val hold = PressInteraction.Press(Offset.Zero)
                source.emit(hold)
                testScheduler.advanceTimeBy(501L)
                source.emit(PressInteraction.Release(hold))
                taps shouldBe 0
            }
        }
    }
}
