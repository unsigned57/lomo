package com.lomo.app.feature.update

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeAppUpdateDownloadRepository
import com.lomo.app.testing.updateDownloads
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.AppUpdateInstallState
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateDownloadManagerTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()
    private val appUpdateDownloadRepository = FakeAppUpdateDownloadRepository()

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("a failure without a diagnostic shows the localized recovery message") {
            runTest(dispatcher.scheduler) {
                appUpdateDownloadRepository.downloadFlow = flow { throw IOException() }
                val manager = updateDownloads(appUpdateDownloadRepository)
                manager.start(sampleDialogState())
                advanceUntilIdle()
                manager.progressDialogState.value?.installState shouldBe AppUpdateInstallState.Failed("Download failed")
            }
        }

        test("the download dialog follows progress through completion") {
            runTest(dispatcher.scheduler) {
                val gate = CompletableDeferred<Unit>()
                val update = sampleDialogState()

                appUpdateDownloadRepository.downloadFlow = flow {
                    emit(AppUpdateInstallState.Preparing)
                    emit(AppUpdateInstallState.Downloading(progress = 42))
                    gate.await()
                    emit(AppUpdateInstallState.Completed)
                }

                val manager = updateDownloads(appUpdateDownloadRepository)

                manager.start(update)
                advanceUntilIdle()

                manager.progressDialogState.value shouldBe AppUpdateProgressDialogState(
                    update = update,
                    installState = AppUpdateInstallState.Downloading(progress = 42),
                )

                gate.complete(Unit)
                advanceUntilIdle()

                manager.progressDialogState.value shouldBe AppUpdateProgressDialogState(
                    update = update,
                    installState = AppUpdateInstallState.Completed,
                )
            }
        }

        test("the dialog shows preparation while the server is still responding") {
            runTest(dispatcher.scheduler) {
                val gate = CompletableDeferred<Unit>()
                val update = sampleDialogState()

                appUpdateDownloadRepository.downloadFlow = flow {
                    gate.await()
                    emit(AppUpdateInstallState.Downloading(progress = 42))
                }

                val manager = updateDownloads(appUpdateDownloadRepository)

                manager.start(update)
                runCurrent()

                manager.progressDialogState.value shouldBe AppUpdateProgressDialogState(
                    update = update,
                    installState = AppUpdateInstallState.Preparing,
                )

                gate.complete(Unit)
                advanceUntilIdle()
            }
        }

        test("the offer has time to close before the progress dialog opens") {
            runTest(dispatcher.scheduler) {
                val gate = CompletableDeferred<Unit>()
                val update = sampleDialogState()

                appUpdateDownloadRepository.downloadFlow = flow {
                    emit(AppUpdateInstallState.Preparing)
                    gate.await()
                }

                val manager = updateDownloads(appUpdateDownloadRepository)

                manager.start(update)

                manager.progressDialogState.value shouldBe null

                runCurrent()

                manager.progressDialogState.value shouldBe AppUpdateProgressDialogState(
                    update = update,
                    installState = AppUpdateInstallState.Preparing,
                )

                gate.complete(Unit)
                advanceUntilIdle()
            }
        }

        test("missing install permission explains how to recover") {
            runTest(dispatcher.scheduler) {
                val update = sampleDialogState()

                appUpdateDownloadRepository.downloadFlow = flow {
                    emit(
                        AppUpdateInstallState.RequiresInstallPermission(
                            message = "Allow installs from this app to continue.",
                        ),
                    )
                }

                val manager = updateDownloads(appUpdateDownloadRepository)

                manager.start(update)
                advanceUntilIdle()

                manager.progressDialogState.value shouldBe AppUpdateProgressDialogState(
                    update = update,
                    installState = AppUpdateInstallState.RequiresInstallPermission(
                        message = "Allow installs from this app to continue.",
                    ),
                )
            }
        }

        test("repeated taps start only one active download") {
            runTest(dispatcher.scheduler) {
                val gate = CompletableDeferred<Unit>()
                val update = sampleDialogState()

                appUpdateDownloadRepository.downloadFlow = flow {
                    emit(AppUpdateInstallState.Preparing)
                    gate.await()
                    emit(AppUpdateInstallState.Completed)
                }

                val manager = updateDownloads(appUpdateDownloadRepository)

                manager.start(update)
                advanceUntilIdle()
                manager.start(update)
                advanceUntilIdle()

                appUpdateDownloadRepository.downloadAndInstallCalledCount shouldBe 1

                gate.complete(Unit)
                advanceUntilIdle()
            }
        }

        test("cancelling stops the actual download and closes the dialog") {
            runTest(dispatcher.scheduler) {
                val gate = CompletableDeferred<Unit>()

                appUpdateDownloadRepository.downloadFlow = flow {
                    emit(AppUpdateInstallState.Preparing)
                    gate.await()
                }

                val manager = updateDownloads(appUpdateDownloadRepository)

                manager.start(sampleDialogState())
                advanceUntilIdle()

                manager.cancel()
                advanceUntilIdle()

                manager.progressDialogState.value shouldBe null
                appUpdateDownloadRepository.cancelCurrentDownloadCalledCount shouldBe 1
                gate.complete(Unit)
            }
        }
    }

    private fun sampleDialogState(): AppUpdateInfo = AppUpdateInfo(
        url = "https://example.com/releases/1.2.0",
        version = "1.2.0",
        releaseNotes = "notes",
        apkDownloadUrl = "https://example.com/assets/lomo-v1.2.0.apk",
        apkFileName = "lomo-v1.2.0.apk",
        apkSizeBytes = 4096L,
    )
}
