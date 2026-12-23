package com.lomo.app.feature.share

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lomo.app.CapabilityRecoveryAction
import com.lomo.app.CapabilityRecoveryDecision
import com.lomo.app.R
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.LanShareStartupFailure
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoButton
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import kotlinx.collections.immutable.ImmutableList
private val DEVICE_DISCOVERY_ICON_SIZE = 20.dp
private val DEVICE_DISCOVERY_LOADER_SIZE = 14.dp
private val SEARCH_PULSE_ICON_SIZE = 64.dp
private const val SEARCHING_HINT_ALPHA = 0.7f

private sealed interface DiscoveryContent {
    data object Searching : DiscoveryContent
    data object PermissionDenied : DiscoveryContent
    data class Failed(val error: LanShareStartupFailure) : DiscoveryContent
    data class Found(val devices: ImmutableList<DiscoveredDevice>) : DiscoveryContent
}

@Composable
internal fun DeviceDiscoverySection(
    discovery: LanDiscoveryUiState,
    onRequestLanSharePermissions: () -> Unit,
    onExecuteRecoveryAction: (CapabilityRecoveryAction) -> Unit,
    modifier: Modifier = Modifier,
    peers: @Composable (ImmutableList<DiscoveredDevice>) -> Unit,
) {
    val motionScheme = LocalLomoMotion.current.layout
    val content = when {
        discovery.permission == LanSharePermissionState.Denied -> DiscoveryContent.PermissionDenied
        discovery.devices.isNotEmpty() -> DiscoveryContent.Found(discovery.devices)
        discovery.error != null -> DiscoveryContent.Failed(discovery.error)
        else -> DiscoveryContent.Searching
    }
    Column(modifier = modifier) {
        DeviceDiscoveryHeader(
            devices = discovery.devices,
            showSearchingIndicator = discovery.enabled && content == DiscoveryContent.Searching,
        )
        AnimatedContent(
            targetState = content,
            contentKey = { it::class },
            transitionSpec = {
                fadeIn(motionScheme.defaultEffectsSpec()) togetherWith fadeOut(motionScheme.defaultEffectsSpec())
            },
            label = "device-list",
            modifier = Modifier.weight(1f),
        ) { state ->
            when (state) {
                DiscoveryContent.Searching -> DeviceSearchingState(Modifier.fillMaxSize())

                DiscoveryContent.PermissionDenied -> DevicePermissionRequiredState(
                    onRequestLanSharePermissions = onRequestLanSharePermissions,
                    onExecuteRecoveryAction = onExecuteRecoveryAction,
                    modifier = Modifier.fillMaxSize(),
                )

                is DiscoveryContent.Failed -> DeviceDiscoveryErrorState(
                    message = ShareErrorPresenter.message(state.error),
                    onRetry = onRequestLanSharePermissions,
                    modifier = Modifier.fillMaxSize(),
                )

                is DiscoveryContent.Found -> peers(state.devices)
            }
        }
    }
}

@Composable
private fun DeviceSearchingState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        ExpressiveLoadingIndicator(modifier = Modifier.size(SEARCH_PULSE_ICON_SIZE))
        Spacer(modifier = Modifier.height(AppSpacing.Medium))
        Text(
            text = stringResource(R.string.share_searching_devices),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(AppSpacing.ExtraSmall))
        Text(
            text = stringResource(R.string.share_searching_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = SEARCHING_HINT_ALPHA),
        )
    }
}

@Composable
private fun DeviceDiscoveryHeader(devices: ImmutableList<DiscoveredDevice>, showSearchingIndicator: Boolean) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LomoIcon(
                LomoIcons.WifiFind,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(DEVICE_DISCOVERY_ICON_SIZE),
            )
            Spacer(modifier = Modifier.width(AppSpacing.Small))
            Text(
                text = stringResource(R.string.share_nearby_devices),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = pluralStringResource(R.plurals.share_devices_count, devices.size, devices.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (showSearchingIndicator) {
                Spacer(modifier = Modifier.width(AppSpacing.Small))
                ExpressiveLoadingIndicator(
                    modifier = Modifier.size(DEVICE_DISCOVERY_LOADER_SIZE),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Spacer(modifier = Modifier.height(AppSpacing.MediumSmall))
    }
}

@Composable
private fun DevicePermissionRequiredState(
    onRequestLanSharePermissions: () -> Unit,
    onExecuteRecoveryAction: (CapabilityRecoveryAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val fallbackAction = lanSharePermissionRecoveryAction(CapabilityRecoveryDecision.Denied)
    val canRetry = canRetryLanSharePermissionRecovery()
    DeviceDiscoveryPlaceholder(
        title = stringResource(R.string.share_permission_required_title),
        message = stringResource(R.string.share_permission_required_hint),
        primaryActionLabel = stringResource(R.string.action_retry).takeIf { canRetry },
        onPrimaryAction = onRequestLanSharePermissions.takeIf { canRetry },
        secondaryActionLabel = recoveryActionLabel(fallbackAction),
        onSecondaryAction = fallbackAction?.let { action -> { onExecuteRecoveryAction(action) } },
        modifier = modifier,
    )
}

@Composable
private fun recoveryActionLabel(action: CapabilityRecoveryAction?): String? = when (action) {
    CapabilityRecoveryAction.OpenAppSettings -> stringResource(R.string.share_open_settings)

    CapabilityRecoveryAction.RequestRuntimePermissions,
    is CapabilityRecoveryAction.OpenSettings,
    CapabilityRecoveryAction.SelectSafTree,
    CapabilityRecoveryAction.SelectSafDocument,
    null,
    -> null
}

@Composable
private fun DeviceDiscoveryErrorState(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    DeviceDiscoveryPlaceholder(
        title = message,
        message = stringResource(R.string.share_searching_hint),
        primaryActionLabel = stringResource(R.string.action_retry),
        onPrimaryAction = onRetry,
        modifier = modifier,
    )
}

@Composable
private fun DeviceDiscoveryPlaceholder(
    title: String,
    message: String,
    primaryActionLabel: String?,
    onPrimaryAction: (() -> Unit)?,
    modifier: Modifier = Modifier,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.padding(horizontal = AppSpacing.Large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LomoIcon(
            LomoIcons.WifiFind,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(SEARCH_PULSE_ICON_SIZE),
        )
        Spacer(modifier = Modifier.height(AppSpacing.Medium))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(AppSpacing.ExtraSmall))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = SEARCHING_HINT_ALPHA),
        )
        Spacer(modifier = Modifier.height(AppSpacing.Medium))
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (primaryActionLabel != null && onPrimaryAction != null) {
                LomoButton(onClick = onPrimaryAction) {
                    Text(primaryActionLabel)
                }
            }
            if (secondaryActionLabel != null && onSecondaryAction != null) {
                LomoTextButton(onClick = onSecondaryAction) {
                    Text(secondaryActionLabel)
                }
            }
        }
    }
}
