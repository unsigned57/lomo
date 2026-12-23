package com.lomo.app.feature.main

import androidx.compose.ui.unit.dp
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class MemoListScrollbarPaddingPolicyTest : AppFunSpec() {
    init {
        test("memo side padding stays balanced when scrollbar is disabled") {
            val padding = resolveMemoListHorizontalContentPadding(scrollbarEnabled = false)

            (padding.start) shouldBe (16.dp)
            (padding.end) shouldBe (padding.start)
        }

        test("memo side padding stays balanced when scrollbar is enabled") {
            val padding = resolveMemoListHorizontalContentPadding(scrollbarEnabled = true)

            (padding.start) shouldBe (16.dp)
            (padding.end) shouldBe (padding.start)
        }
    }
}
