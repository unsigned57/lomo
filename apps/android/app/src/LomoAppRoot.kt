package com.lomo.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.rememberNavController
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.app.feature.share.LanBatchApprovalDialog
import com.lomo.app.feature.share.LanPairingConfirmationDialog
import com.lomo.app.feature.update.AppUpdateViewModel
import com.lomo.app.feature.update.LomoAppUpdateDialog
import com.lomo.app.feature.update.LomoAppUpdateProgressDialog
import com.lomo.app.navigation.LomoNavHost
import com.lomo.app.presentation.markdown.FullscreenVideoPlayerHost
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.repository.LanShareService
import com.lomo.ui.benchmark.benchmarkAnchorRoot
import com.lomo.ui.component.common.LocalLomoHazeState
import com.lomo.ui.component.media.GlobalAudioMiniPlayerBar
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

private const val LOMO_APP_ROOT_HAZE_Z_INDEX = 0f
private const val LOMO_APP_ROOT_HAZE_KEY = "lomo-app-root"

@Composable
internal fun LomoAppRoot(
    shareServiceManager: LanShareService,
    modifier: Modifier = Modifier,
    foregroundEntryIdState: androidx.compose.runtime.State<Long>? = null,
    suppressForegroundAutoInput: Boolean = false,
    pendingLaunchNavigation: PendingLaunchNavigationRequest? = null,
    onConsumeLaunchNavigation: (Long) -> Unit = {},
    appUpdateViewModel: AppUpdateViewModel = injectedKoinViewModel(),
) {
    val updateDialogState by appUpdateViewModel.dialogState.collectAsStateWithLifecycle()
    val progressDialogState by appUpdateViewModel.progressDialogState.collectAsStateWithLifecycle()
    val lanShareEnabled by shareServiceManager.lanShareEnabled.collectAsStateWithLifecycle(
        PreferenceDefaults.LAN_SHARE_ENABLED,
    )
    val incomingBatches by shareServiceManager.incomingBatches.collectAsStateWithLifecycle()
    val pendingPairing by shareServiceManager.pendingPairing.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val appHazeState = rememberHazeState()

    CompositionLocalProvider(LocalLomoHazeState provides appHazeState) {
        LomoAppUpdateDialog(
            dialogState = updateDialogState,
            onDismiss = appUpdateViewModel::dismissUpdateDialog,
            onStartInAppUpdate = appUpdateViewModel::startInAppUpdate,
            onOpenReleasePage = uriHandler::openUri,
        )
        LomoAppUpdateProgressDialog(
            state = progressDialogState,
            onCancel = appUpdateViewModel::cancelInAppUpdate,
            onRetry = appUpdateViewModel::retryInAppUpdate,
            onOpenInstallPermissionSettings = { context.openInstallPermissionSettings() },
            onOpenReleasePage = uriHandler::openUri,
            onDismiss = appUpdateViewModel::dismissProgressDialog,
        )

        Surface(
            modifier =
            modifier
                .fillMaxSize()
                .hazeSource(
                    state = appHazeState,
                    zIndex = LOMO_APP_ROOT_HAZE_Z_INDEX,
                    key = LOMO_APP_ROOT_HAZE_KEY,
                )
                .benchmarkAnchorRoot(BenchmarkAnchorContract.APP_ROOT),
            color = MaterialTheme.colorScheme.background,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                LomoNavHost(
                    lanShareEnabled = lanShareEnabled,
                    navController = rememberNavController(),
                    foregroundEntryIdState = foregroundEntryIdState,
                    suppressForegroundAutoInput = suppressForegroundAutoInput,
                    pendingLaunchNavigation = pendingLaunchNavigation,
                    onConsumeLaunchNavigation = onConsumeLaunchNavigation,
                )
                GlobalAudioMiniPlayerBar(modifier = Modifier.align(Alignment.BottomCenter))
                pendingPairing?.let { pairing ->
                    LanPairingConfirmationDialog(
                        request = pairing,
                        onConfirm = shareServiceManager::confirmPairing,
                        onDecline = shareServiceManager::declinePairing,
                    )
                }
                incomingBatches.forEach { batch ->
                    androidx.compose.runtime.key(batch.batchId) {
                        LanBatchApprovalDialog(
                            batch = batch,
                            onApprove = shareServiceManager::approveIncoming,
                            onReject = shareServiceManager::rejectIncoming,
                        )
                    }
                }
                FullscreenVideoPlayerHost()
            }
        }
    }
}

private fun Context.openInstallPermissionSettings() {
    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
        data = "package:$packageName".toUri()
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = "package:$packageName".toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }
}
