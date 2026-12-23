package com.lomo.app.feature.share

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.R
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.WorkspaceMirrorStatus
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoButton
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoOutlinedButton
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.common.lomoListItemMotion
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback

private val MIRROR_STATUS_ICON_SIZE = 20.dp
private val MIRROR_STATUS_LOADER_SIZE = 18.dp
private val MIRROR_DEVICE_TRAILING_ICON_SIZE = 20.dp
private val MIRROR_EMPTY_ICON_SIZE = 64.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceMirrorScreen(onBack: () -> Unit, viewModel: WorkspaceMirrorViewModel = injectedKoinViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val haptic = LocalAppHapticFeedback.current
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val recoveryExecutor = rememberCapabilityRecoveryExecutor()
    val requestPermission = rememberLanShareNetworkPermissionRequester(
        shouldRequestPermissions = state.discovery.enabled,
        onPermissionGranted = viewModel.lan::granted,
        onPermissionDenied = viewModel.lan::denied,
    )

    val canSelectPeer = when (state.status) {
        is WorkspaceMirrorStatus.Awaiting,
        WorkspaceMirrorStatus.Receiving,
        WorkspaceMirrorStatus.Cancelling,
        WorkspaceMirrorStatus.Sending,
        -> false

        else -> true
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workspace_mirror_title)) },
                navigationIcon = {
                    LomoIconButton(onClick = {
                        haptic.medium()
                        onBack()
                    }) {
                        LomoIcon(LomoIcons.ArrowBack, stringResource(R.string.back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = AppSpacing.ScreenHorizontalPadding),
        ) {
            Spacer(Modifier.height(AppSpacing.Small))
            WorkspaceMirrorInstructionsCard()
            if (state.status != WorkspaceMirrorStatus.Idle) {
                Spacer(Modifier.height(AppSpacing.MediumSmall))
                WorkspaceMirrorStatusBanner(
                    state = state,
                    onCancelReceive = viewModel.mirror::cancelReceive,
                )
            }
            Spacer(Modifier.height(AppSpacing.Medium))
            WorkspaceMirrorPeerSection(
                state = state,
                canSelectPeer = canSelectPeer,
                onRequestPermissions = requestPermission,
                onExecuteRecoveryAction = { action -> recoveryExecutor.execute(action) },
                onPair = viewModel.mirror::pair,
                onReceive = viewModel.mirror::receive,
                onSend = viewModel.mirror::send,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun WorkspaceMirrorInstructionsCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = AppShapes.Large,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.Medium),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
        ) {
            LomoIcon(
                icon = LomoIcons.Devices,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(MIRROR_STATUS_ICON_SIZE),
            )
            Text(
                text = stringResource(R.string.workspace_mirror_instructions),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private data class MirrorBannerVisual(
    val containerColor: Color,
    val contentColor: Color,
    val icon: LomoIcons?,
    val text: String,
)

@Composable
private fun WorkspaceMirrorStatusBanner(state: WorkspaceMirrorUiState, onCancelReceive: () -> Unit) {
    val motionScheme = LocalLomoMotion.current.layout
    val visual = mirrorBannerVisual(state) ?: return
    val status = state.status
    val showCancel = status is WorkspaceMirrorStatus.Awaiting || status == WorkspaceMirrorStatus.Receiving

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = visual.containerColor,
        shape = AppShapes.Medium,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = motionScheme.defaultSpatialSpec())
                .padding(AppSpacing.Medium),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (visual.icon != null) {
                    LomoIcon(
                        icon = visual.icon,
                        contentDescription = null,
                        tint = visual.contentColor,
                        modifier = Modifier.size(MIRROR_STATUS_ICON_SIZE),
                    )
                } else {
                    ExpressiveLoadingIndicator(
                        modifier = Modifier.size(MIRROR_STATUS_LOADER_SIZE),
                        color = visual.contentColor,
                    )
                }
                Spacer(Modifier.width(AppSpacing.Small))
                Text(
                    text = visual.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = visual.contentColor,
                )
            }
            if (showCancel) {
                Spacer(Modifier.height(AppSpacing.ExtraSmall))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    LomoTextButton(onClick = onCancelReceive) {
                        Text(stringResource(R.string.workspace_mirror_cancel_receive))
                    }
                }
            }
        }
    }
}

@Composable
private fun mirrorBannerVisual(state: WorkspaceMirrorUiState): MirrorBannerVisual? = when (val status = state.status) {
    WorkspaceMirrorStatus.Idle -> null

    is WorkspaceMirrorStatus.Awaiting -> MirrorBannerVisual(
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        icon = null,
        text = stringResource(
            R.string.workspace_mirror_awaiting,
            state.discovery.devices.firstOrNull { it.deviceId == status.peerId }?.name ?: status.peerId,
        ),
    )

    WorkspaceMirrorStatus.Receiving -> MirrorBannerVisual(
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        icon = null,
        text = stringResource(R.string.workspace_mirror_receiving),
    )

    WorkspaceMirrorStatus.Cancelling -> MirrorBannerVisual(
        containerColor = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        icon = null,
        text = stringResource(R.string.workspace_mirror_cancelling),
    )

    WorkspaceMirrorStatus.Sending -> MirrorBannerVisual(
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        icon = null,
        text = stringResource(R.string.workspace_mirror_sending),
    )

    WorkspaceMirrorStatus.Complete -> MirrorBannerVisual(
        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        icon = LomoIcons.CheckCircleFilled,
        text = stringResource(R.string.workspace_mirror_complete),
    )

    is WorkspaceMirrorStatus.Failed -> MirrorBannerVisual(
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        icon = LomoIcons.ErrorFilled,
        text = stringResource(
            R.string.workspace_mirror_failed,
            ShareErrorPresenter.detail(status.diagnostic),
        ),
    )
}

@Composable
private fun WorkspaceMirrorPeerSection(
    state: WorkspaceMirrorUiState,
    canSelectPeer: Boolean,
    onRequestPermissions: () -> Unit,
    onExecuteRecoveryAction: (com.lomo.app.CapabilityRecoveryAction) -> Unit,
    onPair: (DiscoveredDevice) -> Unit,
    onReceive: (DiscoveredDevice) -> Unit,
    onSend: (DiscoveredDevice) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.discovery.enabled) {
        WorkspaceMirrorDisabledState(modifier = modifier.fillMaxSize())
        return
    }
    DeviceDiscoverySection(
        discovery = state.discovery,
        onRequestLanSharePermissions = onRequestPermissions,
        onExecuteRecoveryAction = onExecuteRecoveryAction,
        modifier = modifier,
    ) { devices ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = AppSpacing.ExtraLarge),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
        ) {
            items(devices, key = { it.deviceId }) { device ->
                WorkspaceMirrorDeviceCard(
                    device = device,
                    canSelect = canSelectPeer,
                    onPair = { onPair(device) },
                    onReceive = { onReceive(device) },
                    onSend = { onSend(device) },
                    modifier = Modifier.lomoListItemMotion(this),
                )
            }
        }
    }
}

@Composable
private fun WorkspaceMirrorDisabledState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = AppSpacing.Large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LomoIcon(
            icon = LomoIcons.WifiFind,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(MIRROR_EMPTY_ICON_SIZE),
        )
        Spacer(Modifier.height(AppSpacing.Medium))
        Text(
            text = stringResource(R.string.workspace_mirror_enable_lan),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun WorkspaceMirrorDeviceCard(
    device: DiscoveredDevice,
    canSelect: Boolean,
    onPair: () -> Unit,
    onReceive: () -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = AppShapes.Medium,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DeviceCardAvatar()
                Spacer(Modifier.width(AppSpacing.Medium))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${device.host}:${device.port}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LomoIcon(
                    icon = if (device.trusted) LomoIcons.Lock else LomoIcons.Wifi,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(MIRROR_DEVICE_TRAILING_ICON_SIZE),
                )
            }
            if (device.trusted) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
                ) {
                    LomoOutlinedButton(
                        onClick = onReceive,
                        enabled = canSelect,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.workspace_mirror_receive))
                    }
                    LomoButton(
                        onClick = onSend,
                        enabled = canSelect,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.workspace_mirror_send))
                    }
                }
            } else {
                LomoOutlinedButton(
                    onClick = onPair,
                    enabled = canSelect,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.workspace_mirror_pair))
                }
            }
        }
    }
}
