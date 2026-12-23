package com.lomo.ui.text

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe

class MemoTextLayoutEngineTest : UiComponentsFunSpec() {
    private val measurer = FakeMemoTextMeasurer()
    private val engine = MemoTextLayoutEngine(measurer)

    init {
        test("Chinese lines reach the margin with even gaps while the final line keeps its natural width") {
            val layout = render("中文中文中文中文", width = 44f)
            val first = layout.glyphs(0)
            first.rightEdge() shouldBe (44f plusOrMinus FLOAT_DELTA)
            for (gap in first.gaps()) {
                gap shouldBe (1.33333f plusOrMinus FLOAT_DELTA)
            }
            layout.glyphs(1).rightEdge() shouldBe (40f plusOrMinus FLOAT_DELTA)
        }

        test("Latin words in a justified Chinese paragraph stay together and retain normal spacing") {
            val layout = render("今天设计中文 review 中文排版内容", width = 110f)
            val line = layout.glyphs(0)
            line.rightEdge() shouldBe (110f plusOrMinus FLOAT_DELTA)
            val word = layout.text.indexOf("review")
            layout.selectionRangeAtOffset(word + 3) shouldBe (word until word + 6)
            val letters = line.filter { it.start in word until word + 6 }
            letters.size shouldBe 6
            for (gap in letters.gaps()) gap shouldBe (0f plusOrMinus FLOAT_DELTA)
        }

        test("English-dominant paragraphs keep the right edge ragged") {
            val english = render("alpha beta gamma delta", width = 60f)
            english.visibleText(0) shouldBe "alpha beta"
            english.glyphs(0).rightEdge() shouldBe (49f plusOrMinus FLOAT_DELTA)
            val mixed = render("today review memo 设计", width = 80f)
            mixed.visibleText(0) shouldBe "today review"
            mixed.glyphs(0).rightEdge() shouldBe (59f plusOrMinus FLOAT_DELTA)
        }

        test("configured letter spacing changes the last line and leaves justified margins aligned") {
            val layout = render("中文中文中文中文", width = 44f, spacing = 1f)
            layout.glyphs(0, spacing = 1f).rightEdge() shouldBe (44f plusOrMinus FLOAT_DELTA)
            layout.glyphs(1, spacing = 1f).rightEdge() shouldBe (43f plusOrMinus FLOAT_DELTA)
        }

        test("opening and closing marks and protected link interiors stay flush with adjacent text") {
            val layout = engine.layout(
                MemoTextLayoutInput(
                    text = "中文「链接文本」中文",
                    maxWidthPx = 74f,
                    fontSizePx = 20f,
                    protectedRanges = listOf(MemoTextProtectedRange(start = 3, end = 7)),
                ),
            )
            val line = layout.glyphs(0)
            line.rightEdge() shouldBe (74f plusOrMinus FLOAT_DELTA)
            line.gaps().first() shouldBe (2f plusOrMinus FLOAT_DELTA)
            for (gap in line.gaps().drop(1)) gap shouldBe (0f plusOrMinus FLOAT_DELTA)
        }

        test("a gap at 0.15em is allowed and a larger gap leaves the line ragged") {
            val exact = render("中文中文中文中文", width = 44.5f)
            for (gap in exact.glyphs(0).gaps()) gap shouldBe (1.5f plusOrMinus FLOAT_DELTA)
            val tooWide = render("中文中文中文中文", width = 45f)
            tooWide.glyphs(0).rightEdge() shouldBe (40f plusOrMinus FLOAT_DELTA)
        }

        test("a Chinese period following a linked phrase wraps with its last glyph inside the canvas") {
            val text = "河边小路。下次再来"
            val layout = engine.layout(
                MemoTextLayoutInput(
                    text = text,
                    maxWidthPx = 42f,
                    fontSizePx = 10f,
                    protectedRanges = listOf(MemoTextProtectedRange(2, 4)),
                ),
            )
            layout.visibleText(0) shouldBe "河边小"
            layout.visibleText(1).take(2) shouldBe "路。"
            layout.glyphs(1).first().start shouldBe 3
            layout.lines.indices.joinToString("") { layout.visibleText(it) } shouldBe text
            layout.lines.all { it.visualWidthPx <= 42f + FLOAT_DELTA } shouldBe true
        }

        test("consecutive closing marks wrap with their preceding word and respect letter spacing") {
            val layout = engine.layout(
                MemoTextLayoutInput(
                    text = "中文中文。」继续",
                    maxWidthPx = 48f,
                    baseLetterSpacingPx = 1f,
                    fontSizePx = 10f,
                ),
            )
            layout.visibleText(1).take(3) shouldBe "文。」"
            layout.lines.all { it.visualWidthPx <= 48f + FLOAT_DELTA } shouldBe true
        }

        test("a period stays on the first line if its measured width fits exactly") {
            val layout = engine.layout(MemoTextLayoutInput("中文中文。继续", maxWidthPx = 46f, fontSizePx = 10f))
            layout.visibleText(0) shouldBe "中文中文。"
            layout.lines.first().visualWidthPx shouldBe (46f plusOrMinus FLOAT_DELTA)
        }

        test("opening punctuation carries to the next line instead of ending the current line") {
            val layout =
                engine.layout(
                    MemoTextLayoutInput(
                        text = "中文中文「文文",
                        maxWidthPx = 46f,
                        baseLetterSpacingPx = 0f,
                        fontSizePx = 10f,
                    ),
                )

            (layout.lines.size > 1) shouldBe true
            layout.visibleText(0).takeLast(1) shouldBe "文"
            layout.visibleText(1).take(1) shouldBe "「"
        }

        test("a comma stays with the previous word without overflowing the text area") {
            val layout =
                engine.layout(
                    MemoTextLayoutInput(
                        text = "word word, word",
                        maxWidthPx = 44f,
                        baseLetterSpacingPx = 0f,
                        fontSizePx = 10f,
                    ),
                )

            (layout.lines.size > 1) shouldBe true
            layout.visibleText(1).take(5) shouldBe "word,"
            layout.lines.all { it.visualWidthPx <= 44f + FLOAT_DELTA } shouldBe true
        }

        test("oversized latin token uses forced character breaks instead of overflowing indefinitely") {
            val layout =
                engine.layout(
                    MemoTextLayoutInput(
                        text = "supercalifragilistic",
                        maxWidthPx = 25f,
                        baseLetterSpacingPx = 0f,
                        fontSizePx = 10f,
                    ),
                )

            (layout.lines.size > 1) shouldBe true
            layout.lines.indices.joinToString("") { layout.visibleText(it) } shouldBe layout.text
            (layout.lines.all { it.visualWidthPx <= 25f + FLOAT_DELTA }) shouldBe true
        }

        test("ellipsis replaces hidden content on final visible line") {
            val layout =
                engine.layout(
                    MemoTextLayoutInput(
                        text = "中文中文中文中文中文中文",
                        maxWidthPx = 44f,
                        maxLines = 1,
                        fontSizePx = 10f,
                        ellipsizeLastVisibleLine = true,
                    ),
                )

            val line = layout.lines.single()
            layout.visibleText(0) shouldBe "中文中"
            (line.ellipsis?.widthPx ?: 0f) shouldBe ((5f) plusOrMinus (FLOAT_DELTA))
            (line.visualWidthPx <= 44f + FLOAT_DELTA) shouldBe true
        }

        test("available height bounds visible lines without expanding the requested limit") {
            resolveMemoTextLayoutMaxLines(Int.MAX_VALUE, 72, 24f) shouldBe 3
            resolveMemoTextLayoutMaxLines(2, 240, 24f) shouldBe 2
            resolveMemoTextLayoutMaxLines(Int.MAX_VALUE, Int.MAX_VALUE, 24f) shouldBe Int.MAX_VALUE
            resolveMemoTextLayoutMaxLines(Int.MAX_VALUE, 1, 24f) shouldBe 1
        }
    }

    private fun render(text: String, width: Float, spacing: Float = 0f): MemoTextLayout =
        engine.layout(MemoTextLayoutInput(text, width, fontSizePx = 10f, baseLetterSpacingPx = spacing))

    private fun MemoTextLayout.glyphs(line: Int, spacing: Float = 0f): List<MemoTextGlyph> = buildList {
        lines[line].forEachGlyph(text, measurer, spacing) { add(it) }
    }

    private fun MemoTextLayout.visibleText(line: Int): String =
        glyphs(line).joinToString("") { text.substring(it.start, it.end) }

    private fun List<MemoTextGlyph>.gaps() = zipWithNext { left, right -> right.xPx - left.xPx - left.widthPx }

    private fun List<MemoTextGlyph>.rightEdge() = last().xPx + last().widthPx

    private companion object {
        private const val FLOAT_DELTA = 0.0001f
    }
}

private class FakeMemoTextMeasurer : MemoTextMeasurer {
    override fun measureText(text: String, start: Int, end: Int): Float {
        var width = 0f
        var index = start
        while (index < end) {
            val codePoint = Character.codePointAt(text, index)
            width +=
                when {
                    Character.isWhitespace(codePoint) -> 4f
                    Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN -> 10f
                    codePoint.toChar().isChineseLayoutPunctuationForTest() -> 6f
                    else -> 5f
                }
            index += Character.charCount(codePoint)
        }
        return width
    }
}

private fun Char.isChineseLayoutPunctuationForTest(): Boolean = this == '「' || this == '」' || this == '，' || this == '。'
