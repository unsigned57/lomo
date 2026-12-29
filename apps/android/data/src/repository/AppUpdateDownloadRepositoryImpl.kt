package com.lomo.data.repository

import com.lomo.data.resources.DataAndroidResources
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.AppUpdateInstallAttempt
import com.lomo.domain.model.AppUpdateInstallPhase
import com.lomo.domain.model.AppUpdateInstallState
import com.lomo.domain.model.AppUpdateInstallerOutcome
import com.lomo.domain.repository.AppUpdateDownloadRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

class AppUpdateDownloadRepositoryImpl internal constructor(
    private val context: android.content.Context,
    private val resources: DataAndroidResources,
    private val downloader: AppUpdateApkDownloader,
    private val apkVerifier: AppUpdateApkVerifier,
    private val installerResultObserver: AppUpdateInstallerResultObserver,
    private val attemptStore: AppUpdateInstallAttemptStore =
        JsonFileAppUpdateInstallAttemptStore(File(context.filesDir, "update-install/attempt.json")),
    private val installerLauncher: AppUpdateInstallerLauncher =
        FileProviderAppUpdateInstallerLauncher(context, resources),
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    private val applicationScope: CoroutineScope? = null,
) : AppUpdateDownloadRepository {
    @Volatile
    // behavior-contract: stateful-var-ok: this is process-owned resource/lease/job handle, not a query cache
    private var currentDownloadJob: Job? = null

    override fun observeInstallAttempt(): Flow<AppUpdateInstallAttempt?> = attemptStore.observe()

    override fun downloadAndInstall(updateInfo: AppUpdateInfo): Flow<AppUpdateInstallState> = flow {
        try {
            currentDownloadJob = currentCoroutineContext()[Job]
            attemptStore.save(
                AppUpdateInstallAttempt(
                    updateInfo = updateInfo,
                    phase = AppUpdateInstallPhase.Recorded,
                ),
            )
            val downloadUrl =
                updateInfo.apkDownloadUrl?.takeIf { it.isNotBlank() }
                    ?: run {
                        val message = resources.getString(resources.appUpdateMissingApk)
                        attemptStore.save(
                            AppUpdateInstallAttempt(
                                updateInfo = updateInfo,
                                phase = AppUpdateInstallPhase.Failed,
                                failureMessage = message,
                            ),
                        )
                        emit(AppUpdateInstallState.Failed(message))
                        return@flow
                    }

            if (!context.packageManager.canRequestPackageInstalls()) {
                val message = resources.getString(resources.appUpdateEnableInstalls)
                attemptStore.save(
                    AppUpdateInstallAttempt(
                        updateInfo = updateInfo,
                        phase = AppUpdateInstallPhase.WaitingForInstallPermission,
                        permissionMessage = message,
                    ),
                )
                emit(AppUpdateInstallState.RequiresInstallPermission(message = message))
                return@flow
            }

            attemptStore.save(
                AppUpdateInstallAttempt(
                    updateInfo = updateInfo,
                    phase = AppUpdateInstallPhase.Preparing,
                ),
            )
            emit(AppUpdateInstallState.Preparing)
            val targetFile = downloadApkWithThrottledPersistence(updateInfo = updateInfo, downloadUrl = downloadUrl)
            val downloadedPath = targetFile.absolutePath
            // Terminal record — the loop above already emitted measured per-byte progress.
            // behavior-contract: constant-status-ok: Downloaded carries the completed 100%.
            attemptStore.save(
                AppUpdateInstallAttempt(
                    updateInfo = updateInfo,
                    phase = AppUpdateInstallPhase.Downloaded,
                    progress = 100,
                    downloadedFilePath = downloadedPath,
                ),
            )

            emitPersistedInstallStatesAfterDownload(
                updateInfo = updateInfo,
                targetFile = targetFile,
                downloadedPath = downloadedPath,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordCurrentAttemptFailure(error)
            throw error
        } finally {
            currentDownloadJob = null
        }
    }.flowOn(dispatcherProvider.io)

    override fun cancelCurrentDownload() {
        currentDownloadJob?.cancel()
        val scope = applicationScope
        if (scope != null) {
            scope.launch(dispatcherProvider.io) {
                attemptStore.update { existing ->
                    existing?.copy(phase = AppUpdateInstallPhase.Cancelled)
                }
            }
        } else {
            attemptStore.update { existing ->
                existing?.copy(phase = AppUpdateInstallPhase.Cancelled)
            }
        }
    }

    private suspend fun FlowCollector<AppUpdateInstallState>.downloadApkWithThrottledPersistence(
        updateInfo: AppUpdateInfo,
        downloadUrl: String,
    ): File {
        var lastPersistedProgress = -1
        var lastPersistedAtMs = 0L
        return downloadApk(
            downloadUrl = downloadUrl,
            fileName = updateInfo.apkFileName ?: defaultApkName(updateInfo.version),
        ) { progress ->
            val nowMs = System.nanoTime() / NANOS_PER_MILLISECOND
            val shouldPersist =
                lastPersistedProgress < 0 ||
                    progress >= 100 ||
                    progress - lastPersistedProgress >= PROGRESS_PERSIST_MIN_DELTA ||
                    nowMs - lastPersistedAtMs >= PROGRESS_PERSIST_MIN_INTERVAL_MS
            if (shouldPersist) {
                attemptStore.save(
                    AppUpdateInstallAttempt(
                        updateInfo = updateInfo,
                        phase = AppUpdateInstallPhase.Downloading,
                        progress = progress,
                    ),
                )
                lastPersistedProgress = progress
                lastPersistedAtMs = nowMs
            }
            emit(AppUpdateInstallState.Downloading(progress))
        }
    }

    private suspend fun downloadApk(downloadUrl: String, fileName: String, onProgress: suspend (Int) -> Unit): File {
        currentCoroutineContext().ensureActive()
        val outputDir = File(context.cacheDir, UPDATE_DOWNLOAD_DIRECTORY).apply { mkdirs() }
        val outputFile = File(outputDir, sanitizeFileName(fileName))
        outputFile.delete()

        try {
            downloader.download(
                outputFile = outputFile,
                downloadUrl = downloadUrl,
                onProgress = onProgress,
            )

            if (outputFile.length() <= 0L) {
                throw IOException(resources.getString(resources.appUpdateEmptyFile))
            }
            return outputFile
        } catch (error: AppUpdateDownloadHttpException) {
            throw IOException(resources.getString(resources.appUpdateHttpFailed, error.statusCode), error)
        }
    }

    private fun launchInstaller(apkFile: File) {
        installerLauncher.launch(apkFile)
    }

    private fun recordCurrentAttemptFailure(error: Throwable) {
        attemptStore.update { existing ->
            when {
                existing == null -> null

                existing.phase.isTerminal() -> existing

                existing.phase == AppUpdateInstallPhase.WaitingForInstallPermission -> existing

                else ->
                    existing.copy(
                        phase = AppUpdateInstallPhase.Failed,
                        installerOutcome = null,
                        failureMessage = error.toInstallAttemptFailureMessage(),
                    )
            }
        }
    }

    private suspend fun FlowCollector<AppUpdateInstallState>.emitPersistedInstallStatesAfterDownload(
        updateInfo: AppUpdateInfo,
        targetFile: File,
        downloadedPath: String,
    ) {
        when (val verification = apkVerifier.verify(targetFile, updateInfo)) {
            is DownloadedApkVerificationResult.Invalid -> {
                attemptStore.save(
                    AppUpdateInstallAttempt(
                        updateInfo = updateInfo,
                        phase = AppUpdateInstallPhase.Failed,
                        downloadedFilePath = downloadedPath,
                        failureMessage = verification.message,
                    ),
                )
                emit(AppUpdateInstallState.Failed(verification.message))
                return
            }

            is DownloadedApkVerificationResult.Valid -> {
                val verifiedMetadata = verification.metadata.toDomainMetadata()
                attemptStore.save(
                    AppUpdateInstallAttempt(
                        updateInfo = updateInfo,
                        phase = AppUpdateInstallPhase.Installing,
                        downloadedFilePath = downloadedPath,
                        verifiedPackageMetadata = verifiedMetadata,
                    ),
                )
                emit(AppUpdateInstallState.Installing)
                launchInstaller(targetFile)
                attemptStore.save(
                    AppUpdateInstallAttempt(
                        updateInfo = updateInfo,
                        phase = AppUpdateInstallPhase.WaitingForInstallerResult,
                        downloadedFilePath = downloadedPath,
                        verifiedPackageMetadata = verifiedMetadata,
                    ),
                )
                emit(AppUpdateInstallState.WaitingForInstallerResult)
                when (
                    val installerResult =
                        installerResultObserver.awaitInstallerResult(
                            verifiedDownloadedApk = verification.metadata,
                            updateInfo = updateInfo,
                        )
                ) {
                    AppUpdateInstallerResult.Installed -> {
                        attemptStore.save(
                            AppUpdateInstallAttempt(
                                updateInfo = updateInfo,
                                phase = AppUpdateInstallPhase.Completed,
                                downloadedFilePath = downloadedPath,
                                verifiedPackageMetadata = verifiedMetadata,
                                installerOutcome = AppUpdateInstallerOutcome.Installed,
                            ),
                        )
                        emit(AppUpdateInstallState.Completed)
                    }

                    is AppUpdateInstallerResult.Failed -> {
                        attemptStore.save(
                            AppUpdateInstallAttempt(
                                updateInfo = updateInfo,
                                phase = AppUpdateInstallPhase.Failed,
                                downloadedFilePath = downloadedPath,
                                verifiedPackageMetadata = verifiedMetadata,
                                installerOutcome = AppUpdateInstallerOutcome.Failed(installerResult.message),
                                failureMessage = installerResult.message,
                            ),
                        )
                        emit(AppUpdateInstallState.Failed(installerResult.message))
                    }
                }
            }
        }
    }

    private companion object {
        const val UPDATE_DOWNLOAD_DIRECTORY = "updates"
        const val PROGRESS_PERSIST_MIN_DELTA = 10
        const val PROGRESS_PERSIST_MIN_INTERVAL_MS = 500L
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

private fun Throwable.toInstallAttemptFailureMessage(): String {
    val messageText = message?.takeIf { it.isNotBlank() }
    return if (messageText == null) {
        javaClass.name
    } else {
        messageText
    }
}

private fun sanitizeFileName(rawName: String): String = rawName
    .replace(Regex("[^A-Za-z0-9._-]"), "-")
    .ifBlank { "lomo-update.apk" }

private fun defaultApkName(version: String): String = "lomo-v${version.ifBlank { "latest" }}.apk"
