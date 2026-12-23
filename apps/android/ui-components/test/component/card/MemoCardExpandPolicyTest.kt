package com.lomo.ui.component.card

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoCardExpandPolicyTest : UiComponentsFunSpec() {
    init {
        test("given truncated media when classified then fetching full source remains available") {
            shouldShowMemoCardExpand(1000, 240, hasHiddenContent = true, hasImages = true) shouldBe true
        }
        test("given an image body when taller than the text limit then media remains unfolded") {
            shouldShowMemoCardExpand(1000, 240, hasHiddenContent = false, hasImages = true) shouldBe false
        }
        test("given fitting bodies when measured then expansion stays hidden") {
            listOf(0, 100, 240).forEach { height ->
                shouldShowMemoCardExpand(height, 240, hasHiddenContent = false, hasImages = false) shouldBe false
            }
        }
        test("given one pixel of overflow when measured then expansion is offered") {
            shouldShowMemoCardExpand(241, 240, hasHiddenContent = false, hasImages = false) shouldBe true
        }
        test("given an upstream truncated preview when it fits then full content remains reachable") {
            shouldShowMemoCardExpand(100, 240, hasHiddenContent = true, hasImages = false) shouldBe true
        }
    }
}
