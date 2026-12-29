package com.lomo.domain.model

import com.github.difflib.DiffUtils

/**
 * Lightweight line-based diff backed by java-diff-utils Myers.
 * Produces grouped hunks with context lines for display.
 */
object SimpleLineDiff {
    enum class DiffOp { EQUAL, INSERT, DELETE }

    sealed interface DiffResult {
        data class Computed(val hunks: List<DiffHunk>) : DiffResult

        data class TooLarge(
            val oldLineCount: Int,
            val newLineCount: Int,
            val maxComparedCells: Int,
            val maxDiffLineCount: Int = DEFAULT_MAX_DIFF_LINE_COUNT,
        ) : DiffResult
    }

    data class DiffLine(
        val op: DiffOp,
        val text: String,
        val oldLineNumber: Int? = null,
        val newLineNumber: Int? = null,
    )

    data class DiffHunk(val lines: List<DiffLine>)

    private const val CONTEXT_LINES = 3
    private const val DEFAULT_MAX_COMPARED_CELLS = 250_000
    private const val DEFAULT_MAX_DIFF_LINE_COUNT = 2_000

    fun diff(oldText: String, newText: String): List<DiffHunk> =
        when (val result = diffResult(oldText = oldText, newText = newText)) {
            is DiffResult.Computed -> result.hunks
            is DiffResult.TooLarge -> emptyList()
        }

    fun diffResult(
        oldText: String,
        newText: String,
        maxComparedCells: Int = DEFAULT_MAX_COMPARED_CELLS,
        maxDiffLineCount: Int = DEFAULT_MAX_DIFF_LINE_COUNT,
    ): DiffResult {
        if (oldText == newText) return DiffResult.Computed(emptyList())
        val oldLines = oldText.lines()
        val newLines = newText.lines()
        if (
            exceedsBudget(
                oldLineCount = oldLines.size,
                newLineCount = newLines.size,
                maxComparedCells = maxComparedCells,
                maxDiffLineCount = maxDiffLineCount,
            )
        ) {
            return DiffResult.TooLarge(
                oldLineCount = oldLines.size,
                newLineCount = newLines.size,
                maxComparedCells = maxComparedCells,
                maxDiffLineCount = maxDiffLineCount,
            )
        }

        return DiffResult.Computed(computeHunks(oldLines, newLines))
    }

    private fun exceedsBudget(
        oldLineCount: Int,
        newLineCount: Int,
        maxComparedCells: Int,
        maxDiffLineCount: Int,
    ): Boolean = exceedsComparedCellBudget(
        oldLineCount = oldLineCount,
        newLineCount = newLineCount,
        maxComparedCells = maxComparedCells,
    ) || exceedsDiffLineBudget(
        oldLineCount = oldLineCount,
        newLineCount = newLineCount,
        maxDiffLineCount = maxDiffLineCount,
    )

    private fun exceedsComparedCellBudget(oldLineCount: Int, newLineCount: Int, maxComparedCells: Int): Boolean =
        comparedCellCount(oldLineCount = oldLineCount, newLineCount = newLineCount) >
            maxComparedCells.toLong()

    private fun comparedCellCount(oldLineCount: Int, newLineCount: Int): Long =
        (oldLineCount.toLong() + 1L) * (newLineCount.toLong() + 1L)

    private fun exceedsDiffLineBudget(oldLineCount: Int, newLineCount: Int, maxDiffLineCount: Int): Boolean =
        oldLineCount.toLong() + newLineCount.toLong() > maxDiffLineCount.toLong()

    /** Myers deltas are ordered. Emit only the unchanged lines that belong to a visible hunk. */
    private fun computeHunks(oldLines: List<String>, newLines: List<String>): List<DiffHunk> {
        val deltas = DiffUtils.diff(oldLines, newLines).deltas
        val hunks = mutableListOf<DiffHunk>()
        var oldIndex = 0
        var newIndex = 0

        fun MutableList<DiffLine>.appendContext(endExclusive: Int) {
            while (oldIndex < endExclusive) {
                add(DiffLine(DiffOp.EQUAL, oldLines[oldIndex], oldIndex + 1, newIndex + 1))
                oldIndex += 1
                newIndex += 1
            }
        }

        var next = 0
        while (next < deltas.size) {
            val skipped = (deltas[next].source.position - oldIndex - CONTEXT_LINES).coerceAtLeast(0)
            oldIndex += skipped
            newIndex += skipped
            val lines = mutableListOf<DiffLine>()
            // Changes belong together while their context windows touch.
            do {
                val delta = deltas[next]
                next += 1
                lines.appendContext(delta.source.position)
                for (line in delta.source.lines) {
                    lines.add(DiffLine(DiffOp.DELETE, line, oldIndex + 1, null))
                    oldIndex += 1
                }
                for (line in delta.target.lines) {
                    lines.add(DiffLine(DiffOp.INSERT, line, null, newIndex + 1))
                    newIndex += 1
                }
            } while (next < deltas.size && deltas[next].source.position - oldIndex <= CONTEXT_LINES * 2)
            lines.appendContext(minOf(oldIndex + CONTEXT_LINES, oldLines.size))
            hunks.add(DiffHunk(lines))
        }
        return hunks
    }
}
