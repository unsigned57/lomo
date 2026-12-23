package com.lomo.ui.component.picker

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class SteppedPickerPagingTest : UiComponentsFunSpec() {
    init {
        test("given a step before the last when advancing then it moves to the next step") {
            SteppedPickerPaging.isLastStep(currentIndex = 0, stepCount = 3) shouldBe false
            SteppedPickerPaging.nextStepIndex(currentIndex = 0, stepCount = 3) shouldBe 1
            SteppedPickerPaging.nextStepIndex(currentIndex = 1, stepCount = 3) shouldBe 2
        }

        test("given the final step when advancing then no next step is offered so the caller confirms") {
            SteppedPickerPaging.isLastStep(currentIndex = 2, stepCount = 3) shouldBe true
            SteppedPickerPaging.nextStepIndex(currentIndex = 2, stepCount = 3) shouldBe null
        }

        test("given a single step flow then the only step is already the last") {
            SteppedPickerPaging.isLastStep(currentIndex = 0, stepCount = 1) shouldBe true
            SteppedPickerPaging.nextStepIndex(currentIndex = 0, stepCount = 1) shouldBe null
        }
    }
}
