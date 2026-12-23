package com.lomo.app.feature.update

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeAppUpdateDownloadRepository
import com.lomo.app.testing.updateDownloads
import com.lomo.domain.model.AppUpdateCheckOutcome
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.AppUpdateInstallState
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateStartupOrchestrationContractTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("given startup checks are triggered repeatedly when orchestrated then the check runs once") {
            runTest(dispatcher.scheduler) {
                var startupCheckCallCount = 0
                val orchestrator =
                    UpdateStartupOrchestrator(
                        startupUpdateCheck = {
                            startupCheckCallCount++
                            AppUpdateCheckOutcome.Available(sampleUpdateInfo(version = "2.0.0"))
                        },
                    )

                orchestrator.triggerStartupCheck(this)
                orchestrator.triggerStartupCheck(this)
                advanceUntilIdle()

                startupCheckCallCount shouldBe 1
                assertSoftly(orchestrator.dialogState.value!!) {
                    version shouldBe "2.0.0"
                    apkDownloadUrl shouldBe "https://example.com/assets/lomo-v2.0.0.apk"
                    expectedPackageName shouldBe "com.lomo.app"
                    expectedVersionName shouldBe "2.0.0"
                    expectedVersionCode shouldBe 20L
                }
            }
        }

        test("given an install permission gate when retrying then the retained candidate starts a new attempt") {
            runTest(dispatcher.scheduler) {
                val repository = FakeAppUpdateDownloadRepository()
                val session = updateDownloads(repository)
                val update = sampleUpdateInfo(version = "2.1.0")
                repository.downloadFlow =
                    flow {
                        emit(AppUpdateInstallState.RequiresInstallPermission("Allow installs from this app."))
                    }

                session.start(update)
                advanceUntilIdle()

                session.progressDialogState.value shouldBe
                    AppUpdateProgressDialogState(
                        update = update,
                        installState = AppUpdateInstallState.RequiresInstallPermission("Allow installs from this app."),
                    )

                repository.downloadFlow =
                    flow {
                        emit(AppUpdateInstallState.Completed)
                    }
                session.retry()
                advanceUntilIdle()

                repository.downloadAndInstallCalledCount shouldBe 2
                repository.lastUpdateInfo shouldBe update
                session.progressDialogState.value shouldBe
                    AppUpdateProgressDialogState(
                        update = update,
                        installState = AppUpdateInstallState.Completed,
                    )
            }
        }

        test("given a download failure when retrying then the retained candidate can recover") {
            runTest(dispatcher.scheduler) {
                val repository = FakeAppUpdateDownloadRepository()
                val session = updateDownloads(repository)
                val update = sampleUpdateInfo(version = "2.2.0")
                repository.downloadFlow =
                    flow {
                        throw IOException("network unavailable")
                    }

                session.start(update)
                advanceUntilIdle()

                session.progressDialogState.value shouldBe
                    AppUpdateProgressDialogState(
                        update = update,
                        installState = AppUpdateInstallState.Failed("network unavailable"),
                    )

                repository.downloadFlow =
                    flow {
                        emit(AppUpdateInstallState.Completed)
                    }
                session.retry()
                advanceUntilIdle()

                repository.downloadAndInstallCalledCount shouldBe 2
                session.progressDialogState.value shouldBe
                    AppUpdateProgressDialogState(
                        update = update,
                        installState = AppUpdateInstallState.Completed,
                    )
            }
        }

        test("given no startup update candidate when check finishes then no dialog is exposed") {
            runTest(dispatcher.scheduler) {
                val orchestrator = UpdateStartupOrchestrator(startupUpdateCheck = { AppUpdateCheckOutcome.UpToDate })

                orchestrator.triggerStartupCheck(this)
                advanceUntilIdle()

                orchestrator.dialogState.value.shouldBeNull()
            }
        }

        test("given viewmodel initialization when update state is observed then startup check is not triggered") {
            runTest(dispatcher.scheduler) {
                var startupCheckCallCount = 0
                val orchestrator =
                    UpdateStartupOrchestrator(
                        startupUpdateCheck = {
                            startupCheckCallCount++
                            AppUpdateCheckOutcome.Available(sampleUpdateInfo(version = "2.8.0"))
                        },
                    )
                val viewModel =
                    AppUpdateViewModel(
                        updateStartupOrchestrator = orchestrator,
                        appUpdateDownloadManager = updateDownloads(),
                    )

                advanceUntilIdle()

                startupCheckCallCount shouldBe 0
                viewModel.dialogState.value.shouldBeNull()
            }
        }

        test("given startup check is cancelled when triggered again then the next attempt can expose an update") {
            runTest(dispatcher.scheduler) {
                var startupCheckCallCount = 0
                val orchestrator =
                    UpdateStartupOrchestrator(
                        startupUpdateCheck = {
                            startupCheckCallCount++
                            if (startupCheckCallCount == 1) {
                                throw CancellationException("startup scope cancelled")
                            }
                            AppUpdateCheckOutcome.Available(sampleUpdateInfo(version = "2.3.0"))
                        },
                    )

                orchestrator.triggerStartupCheck(this)
                advanceUntilIdle()

                orchestrator.triggerStartupCheck(this)
                advanceUntilIdle()

                startupCheckCallCount shouldBe 2
                orchestrator.dialogState.value?.version shouldBe "2.3.0"
            }
        }

        test("given startup check fails transiently when triggered again then the next attempt can expose an update") {
            runTest(dispatcher.scheduler) {
                var startupCheckCallCount = 0
                val orchestrator =
                    UpdateStartupOrchestrator(
                        startupUpdateCheck = {
                            startupCheckCallCount++
                            if (startupCheckCallCount == 1) {
                                throw IOException("release endpoint unavailable")
                            }
                            AppUpdateCheckOutcome.Available(sampleUpdateInfo(version = "2.4.0"))
                        },
                    )

                orchestrator.triggerStartupCheck(this)
                advanceUntilIdle()
                orchestrator.dialogState.value.shouldBeNull()

                orchestrator.triggerStartupCheck(this)
                advanceUntilIdle()

                startupCheckCallCount shouldBe 2
                orchestrator.dialogState.value?.version shouldBe "2.4.0"
            }
        }

        test("given cancelled download restarts immediately when old job finishes late then new work stays active") {
            runTest(dispatcher.scheduler) {
                val repository = FakeAppUpdateDownloadRepository()
                val session = updateDownloads(repository)
                val firstUpdate = sampleUpdateInfo(version = "2.5.0")
                val restartedUpdate = sampleUpdateInfo(version = "2.6.0")
                val concurrentUpdate = sampleUpdateInfo(version = "2.7.0")
                val firstCleanupStarted = CompletableDeferred<Unit>()
                val releaseFirstCleanup = CompletableDeferred<Unit>()
                val restartedGate = CompletableDeferred<Unit>()
                repository.downloadFlow =
                    flow {
                        when (repository.downloadAndInstallCalledCount) {
                            1 -> {
                                try {
                                    emit(AppUpdateInstallState.Downloading(progress = 11))
                                    awaitCancellation()
                                } finally {
                                    firstCleanupStarted.complete(Unit)
                                    withContext(NonCancellable) {
                                        releaseFirstCleanup.await()
                                        throw IOException("cancelled connection closed late")
                                    }
                                }
                            }

                            2 -> {
                                emit(AppUpdateInstallState.Downloading(progress = 26))
                                restartedGate.await()
                                emit(AppUpdateInstallState.Completed)
                            }

                            else -> {
                                emit(AppUpdateInstallState.Downloading(progress = 99))
                                awaitCancellation()
                            }
                        }
                    }

                session.start(firstUpdate)
                advanceUntilIdle()

                session.cancel()
                runCurrent()
                firstCleanupStarted.await()

                session.start(restartedUpdate)
                advanceUntilIdle()
                val restartedProgress =
                    AppUpdateProgressDialogState(
                        update = restartedUpdate,
                        installState = AppUpdateInstallState.Downloading(progress = 26),
                    )
                session.progressDialogState.value shouldBe restartedProgress

                releaseFirstCleanup.complete(Unit)
                advanceUntilIdle()

                session.dismissProgressDialog()
                session.progressDialogState.value shouldBe restartedProgress

                session.start(concurrentUpdate)
                advanceUntilIdle()

                repository.downloadAndInstallCalledCount shouldBe 2
                session.progressDialogState.value shouldBe restartedProgress

                restartedGate.complete(Unit)
                advanceUntilIdle()
            }
        }
    }

    private fun sampleUpdateInfo(version: String): AppUpdateInfo = AppUpdateInfo(
        url = "https://example.com/releases/$version",
        version = version,
        releaseNotes = "notes",
        apkDownloadUrl = "https://example.com/assets/lomo-v$version.apk",
        apkFileName = "lomo-v$version.apk",
        apkSizeBytes = 4_096L,
        expectedPackageName = "com.lomo.app",
        expectedVersionName = version,
        expectedVersionCode = version.substringBefore('.').toLong() * 10L,
    )
}
