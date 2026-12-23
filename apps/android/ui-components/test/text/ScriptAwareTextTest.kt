package com.lomo.ui.text

import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class ScriptAwareTextTest : UiComponentsFunSpec() {
    init {
        test("normalize display text keeps markdown markers and technical tokens while spacing mixed prose") {
            val input = "- [ ] 今天review C# 版本v1.2 https://a.com"
            val result = input.normalizeCjkMixedSpacingForDisplay()
            (result) shouldBe ("- [ ] 今天 review C# 版本 v1.2 https://a.com")
        }

        test("normalize display text covers slash in chinese prose but preserves urls") {
            val input = "接口: 输入/输出 https://a.com/a/b"
            val result = input.normalizeCjkMixedSpacingForDisplay()
            (result) shouldBe ("接口： 输入／输出 https://a.com/a/b")
        }

        test("normalize display text converts paired quotes parentheses and dash runs in chinese prose") {
            val input = "她说\"hello\"，然后写下'world'(test)----完成"
            val result = input.normalizeCjkMixedSpacingForDisplay()
            (result) shouldBe ("她说“hello”，然后写下‘world’（test）————完成")
        }

        test("normalize display text keeps apostrophes and technical parentheses in latin tokens") {
            val input = "今天 review it's foo(bar)"
            val result = input.normalizeCjkMixedSpacingForDisplay()
            (result) shouldBe ("今天 review it's foo(bar)")
        }

        test("normalize display text collapses repeated ascii quotes around chinese text") {
            val input = "她写下\"\"中文\"\"，又写下''中文''"
            val result = input.normalizeCjkMixedSpacingForDisplay()
            (result) shouldBe ("她写下“中文”，又写下‘中文’")
        }

        test("mixed CJK prose fits the editor line box without trimming the first or last glyphs") {
            val style = TextStyle().scriptAwareFor("今天 review 很长的一段 mixed text")
            style.lineBreak shouldBe LineBreak.Paragraph
            style.platformStyle shouldBe PlatformTextStyle(includeFontPadding = false)
            style.lineHeightStyle?.alignment shouldBe LineHeightStyle.Alignment.Proportional
            style.lineHeightStyle?.trim shouldBe LineHeightStyle.Trim.None
        }

        test("Chinese quotes and colons retain normal spacing and paragraph line breaking") {
            val style = TextStyle().scriptAwareFor("这是一段很长的“中文引号”段落内容：应该保持两端对齐。")
            style.lineBreak shouldBe LineBreak.Paragraph
            style.fontFeatureSettings shouldBe null
        }
    }
}
