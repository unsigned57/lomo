package com.lomo.app.feature.share

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.R
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.WorkspaceMirrorStatus
import com.lomo.ui.component.common.LomoButton
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoOutlinedButton
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceMirrorScreen(onBack: () -> Unit, viewModel: WorkspaceMirrorViewModel = injectedKoinViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    val requestPermission = rememberLanShareNetworkPermissionRequester(
        shouldRequestPermissions = state.enabled,
        onPermissionGranted = {
            permissionDenied = false
            viewModel.onNetworkPermissionGranted()
        },
        onPermissionDenied = { permissionDenied = true },
    )
    val canSelectPeer = when (state.status) {
        is WorkspaceMirrorStatus.Awaiting,
        WorkspaceMirrorStatus.Receiving,
        WorkspaceMirrorStatus.Cancelling,
        WorkspaceMirrorStatus.Sending,
        -> false

        else -> true
    }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.workspace_mirror_title)) },
            navigationIcon = {
                LomoIconButton(onClick = onBack) {
                    LomoIcon(LomoIcons.ArrowBack, stringResource(R.string.back))
                }
            },
        )
    }) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding),
            contentPadding = PaddingValues(AppSpacing.ScreenHorizontalPadding),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.Medium),
        ) {
            item {
                Text(stringResource(R.string.workspace_mirror_instructions))
                WorkspaceMirrorStatusLine(state, viewModel::cancelReceive)
            }
            when {
                !state.enabled -> item { Text(stringResource(R.string.workspace_mirror_enable_lan)) }

                permissionDenied -> item {
                    LomoButton(
                        onClick = requestPermission,
                    ) { Text(stringResource(R.string.workspace_mirror_permission)) }
                }

                state.devices.isEmpty() -> item { Text(stringResource(R.string.workspace_mirror_discovering)) }

                else -> items(state.devices, key = { it.deviceId }) { device ->
                    WorkspaceMirrorDevice(
                        device = device,
                        canSelect = canSelectPeer,
                        onPair = { viewModel.pair(device) },
                        onReceive = { viewModel.receive(device) },
                        onSend = { viewModel.send(device) },
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceMirrorStatusLine(state: WorkspaceMirrorUiState, onCancelReceive: () -> Unit) {
    val status = state.status
    val text = when (status) {
        WorkspaceMirrorStatus.Idle -> return

        is WorkspaceMirrorStatus.Awaiting -> stringResource(
            R.string.workspace_mirror_awaiting,
            state.devices.firstOrNull { it.deviceId == status.peerId }?.name ?: status.peerId,
        )

        WorkspaceMirrorStatus.Receiving -> stringResource(R.string.workspace_mirror_receiving)

        WorkspaceMirrorStatus.Cancelling -> stringResource(R.string.workspace_mirror_cancelling)

        WorkspaceMirrorStatus.Sending -> stringResource(R.string.workspace_mirror_sending)

        WorkspaceMirrorStatus.Complete -> stringResource(R.string.workspace_mirror_complete)

        is WorkspaceMirrorStatus.Failed -> stringResource(R.string.workspace_mirror_failed, status.diagnostic)
    }
    Text(
        text,
        modifier = Modifier.padding(top = AppSpacing.MediumSmall),
        color = if (status is WorkspaceMirrorStatus.Failed) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    )
    if (status is WorkspaceMirrorStatus.Awaiting || status == WorkspaceMirrorStatus.Receiving) {
        LomoTextButton(onClick = onCancelReceive) { Text(stringResource(R.string.workspace_mirror_cancel_receive)) }
    }
}

@Composable
private fun WorkspaceMirrorDevice(
    device: DiscoveredDevice,
    canSelect: Boolean,
    onPair: () -> Unit,
    onReceive: () -> Unit,
    onSend: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall)) {
        Text(device.name, style = MaterialTheme.typography.titleMedium)
        if (device.trusted) {
            Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall)) {
                LomoOutlinedButton(onClick = onReceive, enabled = canSelect, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.workspace_mirror_receive))
                }
                LomoButton(onClick = onSend, enabled = canSelect, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.workspace_mirror_send))
                }
            }
        } else {
            LomoOutlinedButton(
                onClick = onPair,
                enabled = canSelect,
            ) { Text(stringResource(R.string.workspace_mirror_pair)) }
        }
    }
}
