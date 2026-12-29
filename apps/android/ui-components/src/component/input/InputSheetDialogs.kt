package com.lomo.ui.component.input

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.input_discard_cancel
import com.lomo.ui.generated.resources.input_discard_confirm
import com.lomo.ui.generated.resources.input_discard_message
import com.lomo.ui.generated.resources.input_discard_title
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun InputSheetSubmissionResetEffect(
    inputState: TextFieldState,
    submissionLockSourceText: String,
    onClearSubmissionLock: () -> Unit,
) {
    LaunchedEffect(inputState, submissionLockSourceText) {
        snapshotFlow { inputState.text }.first { !submissionLockSourceText.contentEquals(it) }
        onClearSubmissionLock()
    }
}

@Composable
internal fun InputDiscardDialog(onDismiss: () -> Unit, onConfirmDiscard: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.input_discard_title)) },
        text = { Text(stringResource(Res.string.input_discard_message)) },
        confirmButton = {
            LomoTextButton(onClick = onConfirmDiscard) {
                Text(stringResource(Res.string.input_discard_confirm))
            }
        },
        dismissButton = {
            LomoTextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.input_discard_cancel))
            }
        },
    )
}
