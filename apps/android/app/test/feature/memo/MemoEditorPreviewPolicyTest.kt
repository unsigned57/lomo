package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import com.lomo.ui.component.input.InputEditorDisplayMode
import io.kotest.matchers.shouldBe

class MemoEditorPreviewPolicyTest : AppFunSpec() {
    init {
        test("given edit mode when preview policy is checked then rendering is disabled") {
            shouldRenderMemoEditorPreview(InputEditorDisplayMode.Edit) shouldBe false
        }

        test("given preview mode when preview policy is checked then rendering is enabled") {
            shouldRenderMemoEditorPreview(InputEditorDisplayMode.Preview) shouldBe true
            MEMO_EDITOR_PREVIEW_DEBOUNCE_MILLIS shouldBe 250L
        }
    }
}
