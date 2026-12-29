package com.lomo.app.feature.share

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.domain.model.LanBatchDecision
import com.lomo.domain.model.LanIncomingBatch
import com.lomo.domain.model.LanPairingRequest
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.benchmark.benchmarkAnchorRoot
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.theme.AppSpacing

private const val BYTES_PER_KIBIBYTE = 1_024L
private const val BYTES_PER_MEBIBYTE = 1_048_576L

@Composable
internal fun LanPairingConfirmationDialog(
    request: LanPairingRequest,
    onConfirm: (String) -> Unit,
    onDecline: (String) -> Unit,
) {
    AlertDialog(
        modifier = Modifier.benchmarkAnchorRoot(BenchmarkAnchorContract.LAN_PAIRING_ROOT),
        onDismissRequest = { onDecline(request.pairingId) },
        title = { Text(stringResource(R.string.lan_pairing_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall)) {
                Text(request.peerDisplayName, style = MaterialTheme.typography.titleMedium)
                Text(
                    request.shortCode,
                    modifier = Modifier.fillMaxWidth().benchmarkAnchor(BenchmarkAnchorContract.LAN_PAIRING_CODE),
                    style = MaterialTheme.typography.headlineSmallEmphasized,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    stringResource(R.string.lan_pairing_confirm_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            LomoTextButton(
                modifier = Modifier.benchmarkAnchor(BenchmarkAnchorContract.LAN_PAIRING_CONFIRM),
                onClick = { onConfirm(request.pairingId) },
            ) {
                Text(stringResource(R.string.lan_pairing_code_matches))
            }
        },
        dismissButton = {
            LomoTextButton(onClick = { onDecline(request.pairingId) }) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
internal fun LanBatchApprovalDialog(
    batch: LanIncomingBatch,
    onApprove: (String, String) -> Unit,
    onReject: (String, String) -> Unit,
) {
    AlertDialog(
        modifier = Modifier.benchmarkAnchorRoot(BenchmarkAnchorContract.LAN_BATCH_ROOT),
        onDismissRequest = { onReject(batch.sessionId, batch.batchId) },
        title = { Text(stringResource(R.string.lan_batch_approval_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.Small)) {
                Text(batch.senderDisplayName, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(
                        R.string.lan_batch_approval_summary,
                        pluralStringResource(
                            R.plurals.lan_batch_memo_count,
                            batch.itemCount,
                            batch.itemCount,
                        ),
                        pluralStringResource(
                            R.plurals.lan_batch_attachment_count,
                            batch.attachmentCount,
                            batch.attachmentCount,
                        ),
                        formatLanBytes(batch.totalBytes),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (batch.decision == LanBatchDecision.Approved) {
                    Text(
                        stringResource(
                            R.string.lan_batch_receive_progress,
                            formatLanBytes(batch.confirmedBytes),
                            formatLanBytes(batch.totalBytes),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (batch.titles.isNotEmpty()) {
                    androidx.compose.foundation.lazy.LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(batch.titles.size) { index ->
                            Text(
                                text = batch.titles[index],
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (batch.items.isNotEmpty()) {
                    Text(
                        pluralStringResource(
                            R.plurals.lan_batch_item_results,
                            batch.items.size,
                            batch.items.size,
                        ),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        },
        confirmButton = {
            if (batch.decision == LanBatchDecision.Pending) {
                LomoTextButton(
                    modifier = Modifier.benchmarkAnchor(BenchmarkAnchorContract.LAN_BATCH_APPROVE),
                    onClick = { onApprove(batch.sessionId, batch.batchId) },
                ) {
                    Text(stringResource(R.string.action_accept))
                }
            }
        },
        dismissButton = {
            LomoTextButton(
                modifier = Modifier.benchmarkAnchor(BenchmarkAnchorContract.LAN_BATCH_REJECT),
                onClick = { onReject(batch.sessionId, batch.batchId) },
            ) {
                Text(stringResource(R.string.action_reject))
            }
        },
    )
}

private fun formatLanBytes(bytes: Long): String = when {
    bytes >= BYTES_PER_MEBIBYTE -> "${bytes / BYTES_PER_MEBIBYTE} MB"
    bytes >= BYTES_PER_KIBIBYTE -> "${bytes / BYTES_PER_KIBIBYTE} KB"
    else -> "$bytes B"
}
