package com.lomo.ui.component.markdown

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import com.lomo.ui.text.MemoParagraphText
import com.lomo.ui.text.MemoTextSelectionRegistrar
import com.lomo.ui.theme.memoBodyTextStyle

@Composable
internal fun MDText(
    text: AnnotatedString,
    style: TextStyle?,
    enableTextSelection: Boolean = false,
    contentColor: Color? = null,
    blockKey: Any? = null,
    selectionRegistrar: MemoTextSelectionRegistrar? = null,
    onTapFeedback: (() -> Unit)? = null,
    onBodyClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    if (text.isEmpty()) return

    val themedText = rememberThemedMarkdownText(text = text)
    val baseStyle = style ?: MaterialTheme.typography.memoBodyTextStyle()
    val fallbackColor = contentColor ?: MaterialTheme.colorScheme.onSurface
    val finalStyle =
        remember(baseStyle, fallbackColor, themedText) {
            resolveMarkdownParagraphTextStyle(
                baseStyle = baseStyle,
                fallbackColor = fallbackColor,
                text = themedText,
            )
        }

    MemoParagraphText(
        text = themedText,
        style = finalStyle,
        modifier = Modifier.fillMaxWidth(),
        selectable = enableTextSelection,
        blockKey = blockKey,
        selectionRegistrar = selectionRegistrar,
        onTapFeedback = onTapFeedback,
        onBodyClick = onBodyClick,
        onDoubleClick = onDoubleClick,
        onLongClick = onLongClick,
    )
}
