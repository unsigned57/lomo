package com.lomo.ui.component.common

import androidx.compose.runtime.BroadcastFrameClock
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ModalSheetEntryTest : UiComponentsFunSpec() {
    init {
        test("given cold content when frames precede measurement then entry waits for a measured frame") {
            runTest {
                val frames = BroadcastFrameClock()
                val entry = ModalSheetEntry()
                val opening = launch(frames) { entry.awaitContentFrame() }
                runCurrent()
                frames.sendFrame(1L)
                runCurrent()
                entry.canExpand shouldBe false
                opening.isCompleted shouldBe false
                entry.onContentMeasured(0)
                frames.sendFrame(2L)
                runCurrent()
                entry.canExpand shouldBe false
                entry.onContentMeasured(600)
                runCurrent()
                entry.canExpand shouldBe false
                frames.sendFrame(3L)
                runCurrent()
                entry.canExpand shouldBe true
                opening.isCompleted shouldBe true
            }
        }

        test("given dismissal after layout when the next frame arrives then the cancelled entry stays closed") {
            runTest {
                val frames = BroadcastFrameClock()
                val entry = ModalSheetEntry()
                val opening = launch(frames) { entry.awaitContentFrame() }
                entry.onContentMeasured(600)
                runCurrent()
                opening.cancel()
                runCurrent()
                frames.sendFrame(1L)
                runCurrent()
                opening.isCancelled shouldBe true
                entry.canExpand shouldBe false
            }
        }
    }
}
