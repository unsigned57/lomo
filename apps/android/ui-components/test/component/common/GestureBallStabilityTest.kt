package com.lomo.ui.component.common

import com.lomo.domain.model.QuickBallGesture
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class GestureBallStabilityTest : UiComponentsFunSpec() {
    init {
        test("given an armed swipe when jitter crosses the activation edge then feedback stays stable") {
            val session = GestureBallSession(8f, 24f, 500L)
            session.update(0f, -26f, 100L) shouldBe QuickBallGesture.UP
            session.update(0f, -23f, 120L) shouldBe QuickBallGesture.UP
            session.release() shouldBe QuickBallGesture.UP
        }

        test("given an armed swipe when returned near center then release cancels") {
            val session = GestureBallSession(8f, 24f, 500L)
            session.update(30f, 0f, 100L) shouldBe QuickBallGesture.RIGHT
            session.update(10f, 0f, 120L) shouldBe null
            session.release() shouldBe null
        }
    }
}
