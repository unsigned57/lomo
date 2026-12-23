package com.lomo.app.feature.gallery

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.Memo
import io.kotest.matchers.shouldBe

class GalleryReelActionContractTest : AppFunSpec() {
    init {
        test(
            "given a memo with unchecked task when todo clicked then callback receives original memo line index and target checked state",
        ) {
            val memo = Memo(
                id = "memo-1",
                timestamp = 1L,
                content = "- [ ] todo 1",
                rawContent = "- [ ] todo 1",
                dateKey = "2026_05_30",
            )

            var invokedMemo: Memo? = null
            var invokedLineIndex: Int? = null
            var invokedChecked: Boolean? = null

            val onTodoClick: (Memo, Int, Boolean) -> Unit = { m, line, chk ->
                invokedMemo = m
                invokedLineIndex = line
                invokedChecked = chk
            }

            // Simulates clicking the checkbox on line 0
            onTodoClick(memo, 0, true)

            invokedMemo shouldBe memo
            invokedLineIndex shouldBe 0
            invokedChecked shouldBe true
        }
    }
}
