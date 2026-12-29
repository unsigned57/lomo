package com.lomo.ui.component.diff

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import com.lomo.domain.model.SimpleLineDiff
import kotlinx.collections.immutable.ImmutableList

@Composable
fun DiffViewer(hunks: ImmutableList<SimpleLineDiff.DiffHunk>, modifier: Modifier = Modifier) {
    val horizontalScrollState = rememberScrollState()
    LazyColumn(
        modifier = modifier.heightIn(max = DiffViewerTokens.MaxViewportHeight),
    ) {
        var lineCount = 0
        hunks.forEachIndexed { hunkIndex, hunk ->
            if (hunkIndex > 0) {
                item(key = "sep-$hunkIndex", contentType = "separator") {
                    Text(
                        text = "\u00b7\u00b7\u00b7",
                        style = MaterialTheme.typography.bodySmall,
                        color = DiffViewerTokens.secondaryTextColor(MaterialTheme.colorScheme),
                        modifier =
                        Modifier.padding(
                            vertical = DiffViewerTokens.HunkSeparatorPaddingVertical,
                            horizontal = DiffViewerTokens.HunkSeparatorPaddingHorizontal,
                        ),
                    )
                }
            }
            // Preserve the global line keys, excluding separators, without flattening every row.
            val start = lineCount
            items(
                count = hunk.lines.size,
                key = { index -> "line-${start + index}" },
                contentType = { "line" },
            ) { index ->
                DiffLineRow(hunk.lines[index], horizontalScrollState)
            }
            lineCount += hunk.lines.size
        }
    }
}

@Composable
private fun DiffLineRow(line: SimpleLineDiff.DiffLine, horizontalScrollState: ScrollState) {
    val bgColor = DiffViewerTokens.changedLineBackgroundColor(MaterialTheme.colorScheme, line.op)
    val prefix = when (line.op) {
        SimpleLineDiff.DiffOp.DELETE -> "-"
        SimpleLineDiff.DiffOp.INSERT -> "+"
        SimpleLineDiff.DiffOp.EQUAL -> " "
    }
    val textColor = DiffViewerTokens.lineContentColor(MaterialTheme.colorScheme, line.op)
    val lineNoText = buildString {
        append(line.oldLineNumber?.toString().orEmpty().padStart(DiffViewerTokens.LineNumberWidth))
        append(" ")
        append(line.newLineNumber?.toString().orEmpty().padStart(DiffViewerTokens.LineNumberWidth))
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .horizontalScroll(horizontalScrollState)
            .padding(horizontal = DiffViewerTokens.LinePaddingHorizontal),
    ) {
        Text(
            text = lineNoText,
            fontFamily = FontFamily.Monospace,
            fontSize = DiffViewerTokens.LineNumberFontSize,
            color = DiffViewerTokens.secondaryTextColor(MaterialTheme.colorScheme),
            modifier = Modifier.padding(end = DiffViewerTokens.LineNumberEndPadding),
        )
        Text(
            text = "$prefix ${line.text}",
            fontFamily = FontFamily.Monospace,
            fontSize = DiffViewerTokens.LineContentFontSize,
            color = textColor,
            maxLines = 1,
        )
    }
}
