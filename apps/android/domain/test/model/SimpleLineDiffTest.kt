package com.lomo.domain.model

import com.lomo.domain.model.SimpleLineDiff.DiffOp
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class SimpleLineDiffTest : DomainFunSpec() {
    init {
        test("identical texts produce no hunks") {
            val hunks = SimpleLineDiff.diff("hello\nworld", "hello\nworld")
            (hunks.isEmpty()) shouldBe true
        }

        test("empty old text shows all inserts") {
            val hunks = SimpleLineDiff.diff("", "a\nb")
            val lines = hunks.flatMap { it.lines }
            (lines.all { it.op == DiffOp.INSERT || it.op == DiffOp.DELETE }) shouldBe true
        }

        test("empty new text shows all deletes") {
            val hunks = SimpleLineDiff.diff("a\nb", "")
            val lines = hunks.flatMap { it.lines }
            (lines.any { it.op == DiffOp.DELETE }) shouldBe true
        }

        test("single line change produces one hunk with delete and insert") {
            val hunks = SimpleLineDiff.diff("hello", "world")
            hunks.size shouldBe 1
            val lines = hunks[0].lines
            (lines.any { it.op == DiffOp.DELETE && it.text == "hello" }) shouldBe true
            (lines.any { it.op == DiffOp.INSERT && it.text == "world" }) shouldBe true
        }

        test("addition in middle produces correct diff") {
            val old = "a\nb\nc"
            val new = "a\nb\nnew\nc"
            val hunks = SimpleLineDiff.diff(old, new)
            val inserts = hunks.flatMap { it.lines }.filter { it.op == DiffOp.INSERT }
            inserts.size shouldBe 1
            inserts[0].text shouldBe "new"
        }

        test("line numbers are correct") {
            val hunks = SimpleLineDiff.diff("a\nb\nc", "a\nx\nc")
            val lines = hunks.flatMap { it.lines }
            val deletedLine = lines.first { it.op == DiffOp.DELETE }
            val insertedLine = lines.first { it.op == DiffOp.INSERT }
            deletedLine.oldLineNumber shouldBe 2
            insertedLine.newLineNumber shouldBe 2
        }

        test("changes share a hunk until there is a gap in the displayed context") {
            val prefix = (1..10).map { "line$it" }
            for (distance in listOf(6, 7, 10)) {
                val middle = (12 until 12 + distance).map { "line$it" }
                val oldLines = prefix + "old1" + middle + "old2"
                val newLines = prefix + "new1" + middle + "new2"
                val hunks = SimpleLineDiff.diff(oldLines.joinToString("\n"), newLines.joinToString("\n"))
                val first = listOf("line8", "line9", "line10", "old1", "new1") + middle.take(3)
                val last = middle.takeLast(3) + listOf("old2", "new2")
                hunks.map { hunk -> hunk.lines.map { it.text } } shouldBe
                    if (distance == 6) listOf(first + last) else listOf(first, last)
            }
        }

        test(
            "given line pair product exceeds the compared-cell budget when result requested then too large result is returned",
        ) {
            val oldText = (1..4).joinToString("\n") { line -> "old-$line" }
            val newText = (1..5).joinToString("\n") { line -> "new-$line" }

            val result = SimpleLineDiff.diffResult(
                oldText = oldText,
                newText = newText,
                maxComparedCells = 12,
            )

            val tooLarge = result.shouldBeInstanceOf<SimpleLineDiff.DiffResult.TooLarge>()
            tooLarge.oldLineCount shouldBe 4
            tooLarge.newLineCount shouldBe 5
            tooLarge.maxComparedCells shouldBe 12
        }

        test("emitted ops reconstruct the new text from the old text") {
            // Replaying DELETEs then INSERTs over the old lines must rebuild the
            // new lines exactly — the invariant that makes the emitted hunks a
            // valid edit script regardless of how Myers breaks ties on
            // repeated lines. Every non-EQUAL line sits inside a hunk, so the
            // hunked view alone carries the full edit script.
            val cases =
                listOf(
                    "a\nb\nc" to "a\nx\nc",
                    "a\nb\na\nb" to "a\na\nb\nb",
                    "x\nx\nx" to "x",
                    "" to "a",
                    "a" to "",
                    "same\nsame\nsame" to "same\ndiff\nsame",
                    "one" to "one\ntwo\nthree\nfour\nfive",
                )
            for ((oldText, newText) in cases) {
                val computed = SimpleLineDiff
                    .diffResult(oldText, newText)
                    .shouldBeInstanceOf<SimpleLineDiff.DiffResult.Computed>()
                val ops = computed.hunks.flatMap { it.lines }
                val replay = oldText.lines().toMutableList()
                ops.filter { it.op == DiffOp.DELETE }
                    .sortedByDescending { it.oldLineNumber }
                    .forEach { line ->
                        replay.removeAt(
                            (line.oldLineNumber ?: error("DELETE lacks an old line number")) - 1,
                        )
                    }
                ops.filter { it.op == DiffOp.INSERT }
                    .sortedBy { it.newLineNumber }
                    .forEach { line ->
                        replay.add(
                            (line.newLineNumber ?: error("INSERT lacks a new line number")) - 1,
                            line.text,
                        )
                    }
                replay shouldBe newText.lines()
            }
        }

        test("hunk line numbers reconcile against the source lines") {
            // Every emitted line's numbers must index a real source line:
            // DELETE carries an old position, INSERT a new one, EQUAL both.
            val oldLines = (1..12).map { "line-$it" }
            val newLines =
                oldLines.toMutableList().apply {
                    this[9] = "changed"
                    add(4, "inserted")
                }
            val computed = SimpleLineDiff
                .diffResult(oldLines.joinToString("\n"), newLines.joinToString("\n"))
                .shouldBeInstanceOf<SimpleLineDiff.DiffResult.Computed>()
            for (line in computed.hunks.flatMap { it.lines }) {
                when (line.op) {
                    DiffOp.DELETE -> {
                        line.newLineNumber shouldBe null
                        line.text shouldBe
                            oldLines[(line.oldLineNumber ?: error("DELETE lacks old number")) - 1]
                    }

                    DiffOp.INSERT -> {
                        line.oldLineNumber shouldBe null
                        line.text shouldBe
                            newLines[(line.newLineNumber ?: error("INSERT lacks new number")) - 1]
                    }

                    DiffOp.EQUAL -> {
                        val oldIndex =
                            (line.oldLineNumber ?: error("EQUAL lacks old number")) - 1
                        val newIndex =
                            (line.newLineNumber ?: error("EQUAL lacks new number")) - 1
                        line.text shouldBe oldLines[oldIndex]
                        line.text shouldBe newLines[newIndex]
                    }
                }
            }
        }

        test(
            "given one side exceeds the line budget when the compared-cell product is within budget then too large fallback is returned",
        ) {
            val oldText = (1..50_001).joinToString("\n") { line -> "old-$line" }
            val newText = ""

            val result = SimpleLineDiff.diffResult(oldText = oldText, newText = newText)
            val visibleHunks = SimpleLineDiff.diff(oldText = oldText, newText = newText)

            val tooLarge = result.shouldBeInstanceOf<SimpleLineDiff.DiffResult.TooLarge>()
            tooLarge.oldLineCount shouldBe 50_001
            tooLarge.newLineCount shouldBe 1
            tooLarge.maxComparedCells shouldBe 250_000
            tooLarge.maxDiffLineCount shouldBe 2_000
            visibleHunks shouldBe emptyList()
        }
    }
}
