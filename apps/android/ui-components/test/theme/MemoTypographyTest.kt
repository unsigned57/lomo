package com.lomo.ui.theme

import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lomo.ui.testing.UiComponentsFunSpec
import com.lomo.ui.text.scriptAwareFor
import io.kotest.matchers.shouldBe
import androidx.compose.material3.Typography as MaterialTypography

class MemoTypographyTest : UiComponentsFunSpec() {
    init {
        val typography = MaterialTypography()
        val appTypography = buildAppTypography(FontFamily.SansSerif)
        val defaultScales = TypographyScales()
        val cjkProportionalLineHeight =
            LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Proportional,
                trim = LineHeightStyle.Trim.None,
            )
        val cjkPlatformStyle = PlatformTextStyle(includeFontPadding = false)

        test("letter spacing preferences apply to both displayed and editable CJK text") {
            val scales = TypographyScales(letterSpacingScale = 1.5f)
            val text = "今天 review memo"
            typography.memoBodyTextStyle(scales).scriptAwareFor(text).letterSpacing shouldBe 0.6.sp
            typography.memoEditorTextStyle(scales).scriptAwareFor(text).letterSpacing shouldBe 0.6.sp
        }

        test("material body medium follows the current Material type scale") {
            (appTypography.bodyMedium.fontSize) shouldBe (14.sp)
            (appTypography.bodyMedium.lineHeight) shouldBe (20.sp)
            (appTypography.bodyMedium.letterSpacing) shouldBe (0.2.sp)
        }

        test("memo body and editor share the Expressive reading metrics") {
            val body = typography.memoBodyTextStyle(defaultScales)
            val editor = typography.memoEditorTextStyle(defaultScales)
            val hint = typography.memoHintTextStyle(defaultScales)

            (body.fontSize) shouldBe (14.sp)
            (body.lineHeight) shouldBe (21.sp)
            (body.letterSpacing) shouldBe (0.1.sp)
            body.platformStyle shouldBe cjkPlatformStyle

            (editor.fontSize) shouldBe (body.fontSize)
            (editor.lineHeight) shouldBe (body.lineHeight)
            (editor.letterSpacing) shouldBe (body.letterSpacing)

            (hint.fontSize) shouldBe (body.fontSize)
            (hint.lineHeight) shouldBe (body.lineHeight)
            (hint.letterSpacing) shouldBe (body.letterSpacing)
        }

        test("memo summary shares the Expressive reading rhythm") {
            val summary = typography.memoSummaryTextStyle(defaultScales)

            (summary.fontSize) shouldBe (14.sp)
            (summary.lineHeight) shouldBe (21.sp)
            (summary.letterSpacing) shouldBe (0.1.sp)
            summary.platformStyle shouldBe cjkPlatformStyle
        }

        test("memo paragraph block spacing stays clearly balanced with the reading line rhythm") {
            (memoParagraphBlockSpacing(defaultScales)) shouldBe (6.dp)
        }

        test("memo editor style aligns CJK glyphs proportionally and disables Android font padding") {
            val editor = appTypography.memoEditorTextStyle(defaultScales)

            (editor.lineHeightStyle) shouldBe (cjkProportionalLineHeight)
            (editor.platformStyle) shouldBe (cjkPlatformStyle)
        }

        test("memo hint style aligns CJK glyphs proportionally and disables Android font padding") {
            val hint = appTypography.memoHintTextStyle(defaultScales)

            (hint.lineHeightStyle) shouldBe (cjkProportionalLineHeight)
            (hint.platformStyle) shouldBe (cjkPlatformStyle)
        }

        test("memo body and list styles in the app typography do not opt into CJK centering") {
            val body = appTypography.memoBodyTextStyle(defaultScales)
            val list = appTypography.memoListTextStyle(defaultScales)

            (body.lineHeightStyle) shouldBe (null)
            (list.lineHeightStyle) shouldBe (null)
        }
    }
}
