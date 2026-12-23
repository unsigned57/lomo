package com.lomo.app.feature.memo

import androidx.compose.ui.unit.dp
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class ReminderIntervalChoiceLayoutPolicyTest : AppFunSpec() {
    init {
        test("interval choices have one fixed visual size and spacing") {
            ReminderIntervalChoiceLayoutPolicy.spec() shouldBe
                ReminderIntervalChoiceLayoutSpec(
                    choiceWidth = 72.dp,
                    choiceHeight = 40.dp,
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 8.dp,
                )
        }
    }
}
