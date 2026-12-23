package com.lomo.ui.theme

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class TextInteractionColorsTest : UiComponentsFunSpec() {
    private val primary = Color(0xFF1E88E5)
    private val colorScheme = lightColorScheme(primary = primary)

    init {
        test("compose text selection colors use primary handle and lighter background") {
            val selectionColors = memoTextSelectionColors(colorScheme)

            (selectionColors.handleColor) shouldBe (primary)
            (selectionColors.backgroundColor) shouldBe (primary.copy(alpha = memoTextSelectionBackgroundAlpha))
        }

        test("platform selection colors reuse the same primary family") {
            (memoPlatformTextHandleColor(colorScheme)) shouldBe (primary)
            (
                memoPlatformTextSelectionHighlightColor(
                    colorScheme,
                )
                ) shouldBe (primary.copy(alpha = memoTextSelectionBackgroundAlpha))
        }
    }
}
