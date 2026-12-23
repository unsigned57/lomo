package com.lomo.ui.component.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class MarkdownTextStyleResolverTest : UiComponentsFunSpec() {
    init {
        test("unspecified markdown text color falls back to visible theme color") {
            val fallbackColor = Color(0xFF223344)

            val resolved =
                resolveMarkdownParagraphTextStyle(
                    baseStyle = TextStyle(color = Color.Unspecified),
                    fallbackColor = fallbackColor,
                    text = "未完成 todo item",
                )

            (resolved.color) shouldBe (fallbackColor)
            (Color.Unspecified) shouldNotBe (resolved.color)
        }
    }

    init {
        test("explicit markdown text color and decoration stay unchanged") {
            val explicitColor = Color(0xFF667788)
            val fallbackColor = Color(0xFF223344)

            val resolved =
                resolveMarkdownParagraphTextStyle(
                    baseStyle =
                    TextStyle(
                        color = explicitColor,
                        textDecoration = TextDecoration.LineThrough,
                    ),
                    fallbackColor = fallbackColor,
                    text = "已完成 todo item",
                )

            (resolved.color) shouldBe (explicitColor)
            (resolved.textDecoration) shouldBe (TextDecoration.LineThrough)
        }
    }
}
