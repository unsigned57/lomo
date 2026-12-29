package com.lomo.app.feature.memo

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.ui.text.input.TextFieldValue
import com.lomo.ui.component.input.applyInputHiddenTextEdit

/** Applies only buffer edits: no outside state mutation or asynchronous value acknowledgement. */
internal fun memoEditorInputTransformation(content: () -> MemoEditorContentState): InputTransformation =
    InputTransformation {
        val projection = content()
        val hiddenRanges = projection.annotations.hiddenRanges
        val hasHidden = hiddenRanges.isNotEmpty()
        val current = asCharSequence()
        if (hasHidden && originalText.contentEquals(current)) return@InputTransformation
        // Fast-path plain edits with no hidden ranges and no inserted newline (avoiding full copies).
        if (!hasHidden) {
            val hasNewline = current.length == originalText.length + 1 &&
                selection.collapsed &&
                selection.start in 1..current.length &&
                current[selection.start - 1] == '\n'
            if (!hasNewline) return@InputTransformation
        }
        val previous = TextFieldValue(originalText.toString(), originalSelection)
        val proposed = TextFieldValue(current.toString(), selection)
        val atomic = if (hasHidden && previous.text == projection.sourceText) {
            applyInputHiddenTextEdit(previous, proposed, hiddenRanges)
        } else {
            proposed
        }
        val continued = autoContinueListMarker(previous, atomic) ?: atomic
        if (continued.text != proposed.text) replace(0, length, continued.text)
        if (continued.selection != selection) selection = continued.selection
    }
