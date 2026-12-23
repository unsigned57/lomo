package com.lomo.ui.component.card

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class MemoCardBodyClampPolicyTest : UiComponentsFunSpec() {
    init {
        test("given an unmeasured text body when the card is collapsed then the clamp applies") {
            shouldClampMemoCardBody(requestedExpanded = false, hasImages = false) shouldBe true
        }
        test("given a collapsed text body whose measured height fits then the clamp still applies") {
            shouldClampMemoCardBody(requestedExpanded = false, hasImages = false) shouldBe true
        }
        test("given a body the user expanded when composed then no clamp applies") {
            shouldClampMemoCardBody(requestedExpanded = true, hasImages = false) shouldBe false
        }
        test("given an image body when composed then media stays unfolded and no clamp applies") {
            shouldClampMemoCardBody(requestedExpanded = false, hasImages = true) shouldBe false
        }
    }
}
