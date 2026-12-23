package com.lomo.app.feature.settings
import com.lomo.app.feature.update.AppUpdateChecker
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeAppRuntimeInfoRepository
import com.lomo.app.testing.updateDownloads
import com.lomo.domain.model.AppUpdateAssetCandidate
import com.lomo.domain.model.AppUpdateAssetVerification
import com.lomo.domain.model.AppUpdateFetchException
import com.lomo.domain.model.AppUpdateFetchFailure
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.LatestAppRelease
import com.lomo.domain.repository.AppUpdateRepository
import com.lomo.domain.usecase.CheckAppUpdateUseCase
import com.lomo.domain.usecase.GetCurrentAppBuildVersionUseCase
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsSystemActionsTest : AppFunSpec() {
    init {
        test("initialization loads current version name") {
            runTest {
                val feature = systemFeature(
                    currentVersion = "0.9.1",
                    appUpdateRepository = FakeAppUpdateRepository(staleRelease()),
                )

                advanceUntilIdle()

                feature.currentVersion.value shouldBe "0.9.1"
                feature.manualUpdateState.value shouldBe SettingsManualUpdateState.Idle
            }
        }

        test("manual update check exposes inline update state and suppresses duplicate requests") {
            runTest(StandardTestDispatcher()) {
                val gate = CompletableDeferred<Unit>()
                var manualChecks = 0
                val fakeAppUpdateRepository = object : AppUpdateRepository {
                    override suspend fun fetchLatestRelease(): LatestAppRelease {
                        manualChecks += 1
                        gate.await()
                        return LatestAppRelease(
                            tagName = "v1.0.0",
                            htmlUrl = "https://example.com/releases/1.0.0",
                            body = "notes",
                            assetCandidates =
                            listOf(
                                verifiedCandidate(
                                    fileName = "lomo-v1.0.0.apk",
                                    downloadUrl = "https://example.com/assets/lomo-v1.0.0.apk",
                                    sizeBytes = 4_096L,
                                    versionName = "1.0.0",
                                ),
                            ),
                        )
                    }
                }

                val feature = systemFeature(
                    currentVersion = "0.9.1",
                    checkUpdatesOnStartupEnabled = false,
                    appUpdateRepository = fakeAppUpdateRepository,
                )

                feature.checkForUpdatesManually()
                runCurrent()

                feature.manualUpdateState.value shouldBe SettingsManualUpdateState.Checking

                feature.checkForUpdatesManually()
                runCurrent()

                manualChecks shouldBe 1

                gate.complete(Unit)
                runCurrent()

                feature.manualUpdateState.value shouldBe SettingsManualUpdateState.UpdateAvailable(
                    dialogState = AppUpdateInfo(
                        url = "https://example.com/releases/1.0.0",
                        version = "1.0.0",
                        releaseNotes = "notes",
                        apkDownloadUrl = "https://example.com/assets/lomo-v1.0.0.apk",
                        apkFileName = "lomo-v1.0.0.apk",
                        apkSizeBytes = 4_096L,
                        expectedPackageName = "com.lomo.app",
                        expectedVersionName = "1.0.0",
                    ),
                )
            }
        }

        test("manual update check exposes up-to-date state when no release is available") {
            runTest {
                val feature = systemFeature(
                    currentVersion = "0.9.1",
                    checkUpdatesOnStartupEnabled = true,
                    appUpdateRepository = FakeAppUpdateRepository(staleRelease()),
                )

                feature.checkForUpdatesManually()
                advanceUntilIdle()

                feature.manualUpdateState.value shouldBe SettingsManualUpdateState.UpToDate
            }
        }

        test("manual update check exposes error state when checker throws") {
            runTest {
                val fakeAppUpdateRepository = object : AppUpdateRepository {
                    override suspend fun fetchLatestRelease(): LatestAppRelease =
                        throw AppUpdateFetchException(AppUpdateFetchFailure.Network("network down"))
                }
                val feature = systemFeature(
                    currentVersion = "0.9.1",
                    checkUpdatesOnStartupEnabled = true,
                    appUpdateRepository = fakeAppUpdateRepository,
                )

                feature.checkForUpdatesManually()
                advanceUntilIdle()

                feature.manualUpdateState.value shouldBe SettingsManualUpdateState.Error("network down")
            }
        }

        test(
            "debug latest release preview exposes a real release dialog even when normal version filtering would hide it",
        ) {
            runTest {
                val latestRelease = LatestAppRelease(
                    tagName = "v1.0.0",
                    htmlUrl = "https://example.com/releases/1.0.0",
                    body = "[FORCE_UPDATE]\npreview notes",
                    assetCandidates =
                    listOf(
                        verifiedCandidate(
                            fileName = "lomo-v1.0.0.apk",
                            downloadUrl = "https://example.com/assets/lomo-v1.0.0.apk",
                            sizeBytes = 8_192L,
                            versionName = "1.0.0",
                        ),
                    ),
                )
                val feature = systemFeature(
                    currentVersion = "1.0.0-DEBUG",
                    checkUpdatesOnStartupEnabled = true,
                    appUpdateRepository = FakeAppUpdateRepository(latestRelease),
                )

                feature.openDebugLatestReleasePreview()
                advanceUntilIdle()

                feature.debugPreviewDialogState.value shouldBe AppUpdateInfo(
                    url = "https://example.com/releases/1.0.0",
                    version = "1.0.0",
                    releaseNotes = "preview notes",
                    apkDownloadUrl = "https://example.com/assets/lomo-v1.0.0.apk",
                    apkFileName = "lomo-v1.0.0.apk",
                    apkSizeBytes = 8_192L,
                    expectedPackageName = "com.lomo.app",
                    expectedVersionName = "1.0.0",
                )
            }
        }
    }

    private class FakeAppUpdateRepository(val latestRelease: LatestAppRelease) : AppUpdateRepository {
        override suspend fun fetchLatestRelease(): LatestAppRelease = latestRelease
    }

    private fun staleRelease(): LatestAppRelease = LatestAppRelease(
        tagName = "v0.9.0",
        htmlUrl = "https://example.com/releases/0.9.0",
        body = "older",
        assetCandidates = emptyList(),
    )

    private suspend fun TestScope.systemFeature(
        currentVersion: String,
        checkUpdatesOnStartupEnabled: Boolean = false,
        appUpdateRepository: AppUpdateRepository,
    ): SettingsSystemActions {
        val appConfigRepository = FakeAppConfigRepository()
        appConfigRepository.setCheckUpdatesOnStartup(checkUpdatesOnStartupEnabled)
        val appRuntimeInfoRepository = FakeAppRuntimeInfoRepository(currentVersion, null)
        return SettingsSystemActions(
            scope = this,
            preferences = appConfigRepository,
            appUpdateChecker = AppUpdateChecker(
                CheckAppUpdateUseCase(appUpdateRepository, appRuntimeInfoRepository, appConfigRepository),
            ),
            version = GetCurrentAppBuildVersionUseCase(appRuntimeInfoRepository),
            appUpdateDownloadManager = updateDownloads(),
        )
    }

    private fun verifiedCandidate(
        fileName: String,
        downloadUrl: String,
        sizeBytes: Long,
        versionName: String,
    ): AppUpdateAssetCandidate = AppUpdateAssetCandidate(
        fileName = fileName,
        downloadUrl = downloadUrl,
        sizeBytes = sizeBytes,
        verification =
        AppUpdateAssetVerification.Verified(
            packageName = "com.lomo.app",
            versionName = versionName,
        ),
    )
}
