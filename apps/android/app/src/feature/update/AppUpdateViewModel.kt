package com.lomo.app.feature.update

import androidx.lifecycle.ViewModel
import com.lomo.domain.model.AppUpdateInfo
import kotlinx.coroutines.flow.StateFlow

// behavior-contract: session-facade-ok: wraps update-check/download session; dialog state is owned by orchestrator
class AppUpdateViewModel(
    private val updateStartupOrchestrator: UpdateStartupOrchestrator,
    private val appUpdateDownloadManager: AppUpdateDownloadManager,
) : ViewModel() {
    val dialogState: StateFlow<AppUpdateInfo?> = updateStartupOrchestrator.dialogState
    val progressDialogState: StateFlow<AppUpdateProgressDialogState?> = appUpdateDownloadManager.progressDialogState

    fun startInAppUpdate(update: AppUpdateInfo? = null) {
        val resolvedUpdate = update ?: updateStartupOrchestrator.consumeUpdateDialog() ?: return
        if (update != null) {
            updateStartupOrchestrator.dismissUpdateDialog()
        }
        appUpdateDownloadManager.start(resolvedUpdate)
    }

    fun retryInAppUpdate() {
        appUpdateDownloadManager.retry()
    }

    fun cancelInAppUpdate() {
        appUpdateDownloadManager.cancel()
    }

    fun dismissProgressDialog() {
        appUpdateDownloadManager.dismissProgressDialog()
    }

    fun dismissUpdateDialog() {
        updateStartupOrchestrator.dismissUpdateDialog()
    }
}
