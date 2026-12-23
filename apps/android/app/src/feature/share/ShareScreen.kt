package com.lomo.app.feature.share

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.CapabilityRecoveryAction
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.ShareTransferState
import com.lomo.ui.benchmark.benchmarkAnchorRoot
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.util.LocalAppHapticFeedback

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareScreen(
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ShareViewModel = injectedKoinViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val snackbar = remember { SnackbarHostState() }
    val localState = remember { ShareScreenLocalState() }
    val canSaveDeviceName = localState.canSaveDeviceName(uiState.deviceName)
    val recoveryExecutor = rememberCapabilityRecoveryExecutor()
    val requestPermissions = rememberLanShareNetworkPermissionRequester(
        shouldRequestPermissions = uiState.discovery.enabled,
        onPermissionGranted = viewModel.lan::granted,
        onPermissionDenied = viewModel.lan::denied,
    )
    val haptic = LocalAppHapticFeedback.current
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    LaunchedEffect(uiState.deviceName) {
        if (!localState.isDeviceNameFieldFocused) localState.deviceNameInput = uiState.deviceName
    }
    uiState.operationError?.let { problem ->
        val message = ShareErrorPresenter.message(problem)
        LaunchedEffect(problem) {
            snackbar.showSnackbar(message)
            viewModel.clearOperationError()
        }
    }

    Scaffold(
        modifier =
        modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .benchmarkAnchorRoot(BenchmarkAnchorContract.LAN_SHARE_ROOT),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.share_lan_title)) },
                navigationIcon = {
                    LomoIconButton(onClick = {
                        haptic.medium()
                        onBackClick()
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
            modifier =
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = AppSpacing.ScreenHorizontalPadding),
        ) {
            LanShareSettingsCard(
                deviceNameInput = localState.deviceNameInput,
                saveNameEnabled = canSaveDeviceName,
                onDeviceNameInputChange = { localState.deviceNameInput = it },
                onNameFieldFocusChanged = { localState.isDeviceNameFieldFocused = it },
                onSaveDeviceName = {
                    if (canSaveDeviceName) {
                        viewModel.updateLanShareDeviceName(localState.deviceNameInput)
                    }
                },
                onUseSystemDeviceName = {
                    localState.deviceNameInput = ""
                    viewModel.updateLanShareDeviceName("")
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(AppSpacing.MediumSmall))
            MemoPreviewCard(uiState.memoContent, Modifier.fillMaxWidth())
            Spacer(Modifier.height(AppSpacing.Medium))
            if (uiState.transferState !is ShareTransferState.Idle) {
                TransferStateBanner(
                    state = uiState.transferState,
                    onDismiss = viewModel::resetTransferState,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(AppSpacing.MediumSmall))
            }
            DeviceDiscoverySection(
                discovery = uiState.discovery,
                onRequestLanSharePermissions = requestPermissions,
                onExecuteRecoveryAction = { action: CapabilityRecoveryAction -> recoveryExecutor.execute(action) },
                modifier = Modifier.weight(1f),
            ) { devices ->
                DeviceDiscoveryList(devices, uiState.transferState, viewModel::sendMemo, listState)
            }
        }
    }
}
