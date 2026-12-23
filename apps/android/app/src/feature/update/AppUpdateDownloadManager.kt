package com.lomo.app.feature.update

import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.AppUpdateInstallState
import com.lomo.domain.repository.AppUpdateDownloadRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

data class AppUpdateProgressDialogState(val update: AppUpdateInfo, val installState: AppUpdateInstallState)

/** One process-wide download. Only its current attempt may update the dialog. */
class AppUpdateDownloadManager(
    private val repository: AppUpdateDownloadRepository,
    private val scope: CoroutineScope,
    private val downloadFailure: () -> String,
) {
    private val _progressDialogState = MutableStateFlow<AppUpdateProgressDialogState?>(null)
    val progressDialogState: StateFlow<AppUpdateProgressDialogState?> = _progressDialogState.asStateFlow()

    private var activeDownloadJob: Job? = null
    private var retainedCandidate: AppUpdateInfo? = null

    fun start(update: AppUpdateInfo) {
        if (activeDownloadJob?.isActive == true) {
            return
        }
        retainedCandidate = update
        val downloadJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    yield()
                    publishState(update = update, installState = AppUpdateInstallState.Preparing)
                    repository.downloadAndInstall(update).collect { state ->
                        ensureActive()
                        publishState(update, state)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    ensureActive()
                    val reason = error.message?.takeIf(String::isNotBlank) ?: downloadFailure()
                    publishState(update, AppUpdateInstallState.Failed(reason))
                } finally {
                    if (activeDownloadJob === coroutineContext[Job]) {
                        activeDownloadJob = null
                    }
                }
            }
        activeDownloadJob = downloadJob
        downloadJob.start()
    }

    fun retry() {
        val update = retainedCandidate ?: return
        start(update)
    }

    fun cancel() {
        repository.cancelCurrentDownload()
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        _progressDialogState.value = null
    }

    fun dismissProgressDialog() {
        if (activeDownloadJob?.isActive == true) {
            return
        }
        _progressDialogState.value = null
    }

    private fun publishState(update: AppUpdateInfo, installState: AppUpdateInstallState) {
        _progressDialogState.value =
            AppUpdateProgressDialogState(
                update = update,
                installState = installState,
            )
    }
}
