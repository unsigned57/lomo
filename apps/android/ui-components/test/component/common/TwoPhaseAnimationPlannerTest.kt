package com.lomo.ui.component.common

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class TwoPhaseAnimationPlannerTest :
    FunSpec({
        test("given ENTER direction when plan is computed then HEIGHT_FRACTION precedes ALPHA") {
            val steps = TwoPhaseAnimationPlanner.plan(TwoPhaseDirection.ENTER)

            steps.map { it.property } shouldContainExactly
                listOf(TwoPhaseProperty.HEIGHT_FRACTION, TwoPhaseProperty.ALPHA)
        }

        test("given EXIT direction when plan is computed then ALPHA precedes HEIGHT_FRACTION") {
            val steps = TwoPhaseAnimationPlanner.plan(TwoPhaseDirection.EXIT)

            steps.map { it.property } shouldContainExactly
                listOf(TwoPhaseProperty.ALPHA, TwoPhaseProperty.HEIGHT_FRACTION)
        }

        test(
            "given enter and exit when plans are computed then both plans animate exactly two properties sequentially",
        ) {
            val enter = TwoPhaseAnimationPlanner.plan(TwoPhaseDirection.ENTER)
            val exit = TwoPhaseAnimationPlanner.plan(TwoPhaseDirection.EXIT)

            enter shouldHaveSize 2
            exit shouldHaveSize 2
        }

        test("given ENTER direction when plan is computed then both targets expand to 1f") {
            val steps = TwoPhaseAnimationPlanner.plan(TwoPhaseDirection.ENTER)

            steps.map { it.targetValue } shouldContainExactly listOf(1f, 1f)
        }

        test("given EXIT direction when plan is computed then both targets collapse to 0f") {
            val steps = TwoPhaseAnimationPlanner.plan(TwoPhaseDirection.EXIT)

            steps.map { it.targetValue } shouldContainExactly listOf(0f, 0f)
        }

        test("given a started cycle when markSettled is called twice then onSettled fires exactly once") {
            val policy = TwoPhaseSettlePolicy()
            var invokeCount = 0
            policy.markStarted()

            policy.markSettled { invokeCount++ }
            policy.markSettled { invokeCount++ }

            invokeCount shouldBe 1
            policy.isSettled shouldBe true
        }

        test("given a started unsettled cycle when markDisposed with isActive=true then onSettled fires once") {
            val policy = TwoPhaseSettlePolicy()
            var invokeCount = 0
            policy.markStarted()

            policy.markDisposed(isActive = true) { invokeCount++ }

            invokeCount shouldBe 1
            policy.isSettled shouldBe true
        }

        test("given an already settled cycle when markDisposed with isActive=true then onSettled does not fire") {
            val policy = TwoPhaseSettlePolicy()
            var invokeCount = 0
            policy.markStarted()
            policy.markSettled { invokeCount++ }

            policy.markDisposed(isActive = true) { invokeCount++ }

            invokeCount shouldBe 1
            policy.isSettled shouldBe true
        }

        test("given a started unsettled cycle when markDisposed with isActive=false then onSettled does not fire") {
            val policy = TwoPhaseSettlePolicy()
            var invokeCount = 0
            policy.markStarted()

            policy.markDisposed(isActive = false) { invokeCount++ }

            invokeCount shouldBe 0
            policy.isSettled shouldBe false
        }

        test("given a started cycle when markRollback then onSettled does not fire and isSettled is false") {
            val policy = TwoPhaseSettlePolicy()
            var invokeCount = 0
            policy.markStarted()

            policy.markRollback()

            invokeCount shouldBe 0
            policy.isSettled shouldBe false
        }

        test("given a rolled-back cycle when a new cycle starts and settles then onSettled fires for the new cycle") {
            val policy = TwoPhaseSettlePolicy()
            var invokeCount = 0
            policy.markStarted()
            policy.markRollback()

            policy.markStarted()
            policy.markSettled { invokeCount++ }

            invokeCount shouldBe 1
            policy.isSettled shouldBe true
        }

        test("given ENTER direction when startValue is queried then it returns 0f") {
            TwoPhaseAnimationPlanner.startValue(TwoPhaseDirection.ENTER) shouldBe 0f
        }

        test("given EXIT direction when startValue is queried then it returns 1f") {
            TwoPhaseAnimationPlanner.startValue(TwoPhaseDirection.EXIT) shouldBe 1f
        }

        test("given enter and exit flags when active direction is resolved then exactly one direction owns the row") {
            TwoPhaseAnimationPlanner.activeDirection(isEntering = false, isExiting = false) shouldBe null
            TwoPhaseAnimationPlanner.activeDirection(isEntering = true, isExiting = false) shouldBe
                TwoPhaseDirection.ENTER
            TwoPhaseAnimationPlanner.activeDirection(isEntering = false, isExiting = true) shouldBe
                TwoPhaseDirection.EXIT
            TwoPhaseAnimationPlanner.activeDirection(isEntering = true, isExiting = true) shouldBe
                TwoPhaseDirection.EXIT
        }
    })
