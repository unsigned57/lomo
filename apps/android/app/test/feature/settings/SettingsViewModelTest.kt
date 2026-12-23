package com.lomo.app.feature.settings

import com.lomo.app.feature.update.AppUpdateChecker
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeAppRuntimeInfoRepository
import com.lomo.app.testing.fakes.FakeAppUpdateDownloadRepository
import com.lomo.app.testing.fakes.FakeCredentialRepository
import com.lomo.app.testing.fakes.FakeCustomFontStore
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeGitSyncRepository
import com.lomo.app.testing.fakes.FakeLanShareService
import com.lomo.app.testing.fakes.FakeMemoMutationRepository
import com.lomo.app.testing.fakes.FakeMemoSnapshotPreferencesRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.app.testing.fakes.FakeS3SyncRepository
import com.lomo.app.testing.fakes.FakeSyncInboxRepository
import com.lomo.app.testing.fakes.FakeSyncPolicyRepository
import com.lomo.app.testing.fakes.FakeWebDavSyncRepository
import com.lomo.app.testing.fakes.FakeWorkspaceMutationLease
import com.lomo.app.testing.fakes.testCustomFontHost
import com.lomo.app.testing.screen
import com.lomo.app.testing.testAppConfig
import com.lomo.app.testing.updateDownloads
import com.lomo.domain.model.AppUpdateFetchException
import com.lomo.domain.model.AppUpdateFetchFailure
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CustomFontImportResult
import com.lomo.domain.model.CustomFontInfo
import com.lomo.domain.model.CustomFontSource
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.GitSyncErrorCode
import com.lomo.domain.model.LatestAppRelease
import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StoredCredentialStatus
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.model.UnifiedSyncError
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.repository.AppUpdateRepository
import com.lomo.domain.repository.GitSyncRepository
import com.lomo.domain.usecase.CheckAppUpdateUseCase
import com.lomo.domain.usecase.GetCurrentAppBuildVersionUseCase
import com.lomo.domain.usecase.GitRemoteUrlUseCase
import com.lomo.domain.usecase.GitSyncSettingsUseCase
import com.lomo.domain.usecase.MigrationUseCase
import com.lomo.domain.usecase.S3SyncSettingsUseCase
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import com.lomo.domain.usecase.SyncAndRebuildUseCase
import com.lomo.domain.usecase.SyncProviderRegistry
import com.lomo.domain.usecase.WebDavSyncSettingsUseCase
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest : AppFunSpec() {
    private val testDispatcher = StandardTestDispatcher()

    private val appConfigRepository = FakeAppConfigRepository()
    private val fonts = FakeCustomFontStore()
    private val shareServiceManager = FakeLanShareService()
    private val engine = FakeEngineReadinessRepository()
    private val memoSnapshotPreferencesRepository = FakeMemoSnapshotPreferencesRepository()
    private val credentialRepository = FakeCredentialRepository()
    private val migrationRepository = FakeMigrationArchiveRepository()
    private val appRuntimeInfoRepository = FakeAppRuntimeInfoRepository()
    private val appUpdateDownloadRepository = FakeAppUpdateDownloadRepository()
    private val policy = FakeSyncPolicyRepository()
    private val s3 = FakeS3SyncRepository()
    private val dav = FakeWebDavSyncRepository()
    private var syncFailure: Exception? = null
    private var connectionFailure: Exception? = null
    private var connectionResult: UnifiedSyncResult.Immediate =
        UnifiedSyncResult.Success(SyncBackendType.GIT, "connected")
    private val git = object : GitSyncRepository by FakeGitSyncRepository() {
        override suspend fun sync(operation: UnifiedSyncOperation): UnifiedSyncResult {
            syncFailure?.let { throw it }
            return UnifiedSyncResult.Success(SyncBackendType.GIT, "synced")
        }

        override suspend fun testConnection(): UnifiedSyncResult.Immediate {
            connectionFailure?.let { throw it }
            return connectionResult
        }
    }
    private val sync = SyncAndRebuildUseCase(
        FakeMemoMutationRepository(FakeMemoStore()),
        SyncProviderRegistry(
            setOf(git, dav, s3),
        ),
        policy,
    )

    init {
        extension(MainDispatcherExtension(testDispatcher))

        test("a failed manual sync shows an error which can be dismissed") {
            runTest(testDispatcher) {
                syncFailure = IllegalStateException("sync failed")
                val viewModel = openSettings()
                viewModel.features.git.provider.updateEnabled(true)
                runCurrent()
                viewModel.features.git.provider.triggerSyncNow()
                runCurrent()
                viewModel.uiState.value.operationError shouldBe SettingsOperationError.Message(
                    "Failed to run Git sync: sync failed",
                )
                viewModel.clearOperationError()
                runCurrent()
                viewModel.uiState.value.operationError shouldBe null
            }
        }

        test("a failed Git connection stays on its own panel and a successful retry replaces it") {
            runTest(testDispatcher) {
                connectionFailure = IllegalStateException("network down")
                val viewModel = openSettings()
                val gitActions = viewModel.features.git.provider
                gitActions.testConnection()
                runCurrent()
                val state = viewModel.uiState.value
                state.git.providerSettings.connectionTestState shouldBe RemoteProviderConnectionTestState.Error(
                    provider = SyncBackendType.GIT,
                    providerCode = GitSyncErrorCode.UNKNOWN.name,
                    detail = "Failed to test Git connection: network down",
                )
                state.operationError shouldBe null
                state.webDav.providerSettings.connectionTestState shouldBe RemoteProviderConnectionTestState.Idle
                state.s3.providerSettings.connectionTestState shouldBe RemoteProviderConnectionTestState.Idle
                connectionFailure = null
                gitActions.testConnection()
                runCurrent()
                viewModel.uiState.value.git.providerSettings.connectionTestState shouldBe
                    RemoteProviderConnectionTestState.Success("connected")
                gitActions.resetConnectionTestState()
                runCurrent()
                viewModel.uiState.value.git.providerSettings.connectionTestState shouldBe
                    RemoteProviderConnectionTestState.Idle
            }
        }

        test("connection failures preserve the provider code and detail for presentation") {
            runTest(testDispatcher) {
                val detail = "java.net.SocketTimeoutException: timeout\n\tat okhttp3.RealCall.execute"
                connectionResult = UnifiedSyncResult.Error(
                    SyncBackendType.GIT,
                    UnifiedSyncError(SyncBackendType.GIT, detail, providerCode = "UNKNOWN"),
                )
                val viewModel = openSettings()
                viewModel.features.git.provider.testConnection()
                runCurrent()
                viewModel.uiState.value.git.providerSettings.connectionTestState shouldBe
                    RemoteProviderConnectionTestState.Error(SyncBackendType.GIT, GitSyncErrorCode.UNKNOWN.name, detail)
            }
        }

        test("unreadable credentials remain distinguishable from missing credentials") {
            runTest(testDispatcher) {
                credentialRepository.setFieldStatus(CredentialField.GIT_TOKEN, StoredCredentialStatus.Unreadable)
                val viewModel = openSettings()
                viewModel.uiState.value.git.providerSettings.credentials.statusFor(
                    CredentialField.GIT_TOKEN,
                ) shouldBe
                    StoredCredentialStatus.Unreadable
            }
        }

        test("saved and removed credentials are reflected while settings remain open") {
            runTest(testDispatcher) {
                val view = openSettings()
                view.features.git.updateGitPat("test-token")
                view.features.webDav.updatePassword("test-password")
                runCurrent()
                fun git() = view.uiState.value.git.providerSettings.credentials.statusFor(CredentialField.GIT_TOKEN)
                fun dav() = view.uiState.value.webDav.providerSettings
                    .credentials.statusFor(CredentialField.WEBDAV_PASSWORD)
                git() shouldBe StoredCredentialStatus.Present
                dav() shouldBe StoredCredentialStatus.Present

                credentialRepository.writeSecret(CredentialField.GIT_TOKEN, null)
                runCurrent()
                git() shouldBe StoredCredentialStatus.Missing
                dav() shouldBe StoredCredentialStatus.Present

                credentialRepository.setFieldStatus(CredentialField.WEBDAV_PASSWORD, StoredCredentialStatus.Unreadable)
                runCurrent()
                dav() shouldBe StoredCredentialStatus.Unreadable
            }
        }

        test("remote switches and refresh choices affect only the selected provider") {
            runTest(testDispatcher) {
                val viewModel = openSettings()
                val features = viewModel.features
                features.webDav.provider.updateEnabled(true)
                features.webDav.provider.updateSyncOnRefresh(true)
                runCurrent()
                policy.observeRemoteSyncBackend().first() shouldBe SyncBackendType.WEBDAV
                features.s3.provider.updateEnabled(true)
                runCurrent()
                policy.observeRemoteSyncBackend().first() shouldBe SyncBackendType.S3
                val state = viewModel.uiState.value
                state.webDav.providerSettings.syncOnRefreshEnabled shouldBe true
                state.s3.providerSettings.syncOnRefreshEnabled shouldBe false
                state.git.providerSettings.syncOnRefreshEnabled shouldBe false
            }
        }

        test("appearance and share preferences update on the active settings screen") {
            runTest(testDispatcher) {
                val viewModel = openSettings()
                val features = viewModel.features
                features.display.updateThemeMode(ThemeMode.DARK)
                features.display.updatePureBlackDark(true)
                features.display.updateTypographyFontSizeScale(1.2f)
                features.interaction.updateShowInputHints(false)
                features.shareCard.updateShareCardSignatureText("Sent by me")
                runCurrent()
                val current = viewModel.uiState.value
                current.display.themeMode shouldBe ThemeMode.DARK
                current.display.pureBlackDark shouldBe true
                current.display.typographyFontSizeScale shouldBe 1.2f
                current.interaction.showInputHints shouldBe false
                current.shareCard.signatureText shouldBe "Sent by me"
            }
        }

        test("a loading directory stays distinct from a directory with no selection") {
            runTest(testDispatcher) {
                val viewModel = screen { createViewModel() }
                viewModel.uiState.value.storage.imageDirectory shouldBe DirectoryDisplayState.Loading
                appConfigRepository.setDisplayName(StorageArea.ROOT, "Notes")
                appConfigRepository.setDisplayName(StorageArea.VOICE, "Audio")
                appConfigRepository.setDisplayName(StorageArea.SYNC_INBOX, "Mail")
                backgroundScope.launch { viewModel.uiState.collect {} }
                runCurrent()
                val folders = viewModel.uiState.value.storage
                folders.rootDirectory shouldBe DirectoryDisplayState.Resolved("Notes")
                folders.voiceDirectory shouldBe DirectoryDisplayState.Resolved("Audio")
                folders.syncInboxDirectory shouldBe DirectoryDisplayState.Resolved("Mail")
                folders.imageDirectory shouldBe DirectoryDisplayState.Resolved(null)
            }
        }

        test("double tap editing and free text copying are independent even after leaving settings") {
            runTest(testDispatcher) {
                val viewModel = openSettings()
                val gestures = viewModel.features.interaction
                for ((edit, copy) in listOf(true to false, true to true, false to true, false to false)) {
                    gestures.updateDoubleTapEditEnabled(edit)
                    gestures.updateFreeTextCopyEnabled(copy)
                    runCurrent()
                    val state = openSettings().uiState.value.interaction
                    state.doubleTapEditEnabled shouldBe edit
                    state.freeTextCopyEnabled shouldBe copy
                }
            }
        }

        test("the saved colors, sharing options and gestures are restored on return") {
            runTest(testDispatcher) {
                val actions = openSettings().features
                val thresholds = CalendarHeatmapThresholds.of(level1Max = 2, level2Max = 5, level3Max = 9)
                val seed = ColorSource.CustomSeed(0xFF112233.toInt())
                actions.display.updateColorSource(seed)
                actions.display.updateCalendarHeatmapThresholds(thresholds)
                actions.interaction.updateHapticFeedback(false)
                actions.interaction.updateQuickSaveOnBackEnabled(true)
                actions.interaction.updateAutoOpenInputOnForeground(true)
                actions.shareCard.updateShareCardShowTime(false)
                actions.shareCard.updateShareCardShowBrand(false)
                actions.shareCard.updateShareCardSignatureText("My notes")
                runCurrent()

                val saved = openSettings().uiState.value
                saved.display.calendarHeatmapThresholds shouldBe thresholds
                saved.display.colorHistory shouldBe listOf(seed.argb)
                saved.display.colorSource shouldBe seed
                saved.interaction.hapticEnabled shouldBe false
                saved.interaction.quickSaveOnBackEnabled shouldBe true
                saved.interaction.autoOpenInputOnForeground shouldBe true
                saved.shareCard shouldBe ShareCardSectionState(false, false, "My notes")
            }
        }

        test("file naming, sync inbox, snapshot limits and update policy survive reopening") {
            runTest(testDispatcher) {
                val actions = openSettings().features
                actions.storage.updateStorageFilenameFormat("yyyyMMdd")
                actions.storage.updateStorageTimestampFormat("HH:mm")
                actions.storage.updateSyncInboxEnabled(true)
                actions.snapshot.updateMemoSnapshotMaxCount(50)
                actions.snapshot.updateMemoSnapshotMaxAgeDays(90)
                actions.snapshot.updateMemoSnapshotsEnabled(false)
                actions.system.updateCheckUpdatesOnStartup(false)
                runCurrent()
                val saved = openSettings().uiState.value
                saved.storage.filenameFormat shouldBe "yyyyMMdd"
                saved.storage.timestampFormat shouldBe "HH:mm"
                saved.storage.syncInboxEnabled shouldBe true
                saved.snapshot shouldBe SnapshotSectionState(false, 50, 90)
                saved.system.checkUpdatesOnStartup shouldBe false
            }
        }

        test("deleting a font only resets the selection if it was in use") {
            runTest(testDispatcher) {
                val imported = CustomFontInfo(id = "test.ttf", displayName = "Test", sizeBytes = 10)
                fonts.setFonts(listOf(imported, imported.copy(id = "another.ttf")))
                fonts.importResult = CustomFontImportResult.Imported(imported)
                val actions = openSettings().features.display
                var result: CustomFontImportResult? = null
                actions.importCustomFont(CustomFontSource { "test".byteInputStream() }, "test.ttf") { result = it }
                runCurrent()
                result shouldBe CustomFontImportResult.Imported(imported)
                val selected = FontPreference.UserImported("test.ttf")
                actions.updateFontPreference(selected)
                runCurrent()
                actions.deleteCustomFont("another.ttf")
                runCurrent()
                val remaining = openSettings().uiState.value.display
                remaining.availableCustomFonts shouldBe listOf(imported)
                remaining.fontPreference shouldBe selected
                actions.deleteCustomFont("test.ttf")
                runCurrent()
                openSettings().uiState.value.display.fontPreference shouldBe FontPreference.SystemDefault
            }
        }

        test("LAN identity, app lock and snapshot history are restored on return to settings") {
            runTest(testDispatcher) {
                val actions = openSettings().features
                actions.lanShare.updateLanShareDeviceName("Pixel")
                actions.lanShare.updateLanShareEnabled(false)
                actions.interaction.updateAppLockEnabled(true)
                actions.snapshot.updateMemoSnapshotMaxCount(50)
                runCurrent()
                val restored = openSettings().uiState.value
                restored.interaction.appLockEnabled shouldBe true
                restored.lanShare shouldBe LanShareSectionState(false, "Pixel")
                restored.snapshot.memoSnapshotMaxCount shouldBe 50
            }
        }

        test("S3 selections and credential status reappear after reopening settings") {
            runTest(testDispatcher) {
                s3.updateS3SyncEnabled(true)
                val actions = openSettings().features.s3
                actions.updateBucket("vault")
                actions.updateLocalSyncDirectory("content://tree/primary%3AObsidian")
                actions.updatePathStyle(S3PathStyle.PATH_STYLE)
                actions.updateEncryptionMode(S3EncryptionMode.RCLONE_CRYPT)
                actions.updateRcloneFilenameEncryption(S3RcloneFilenameEncryption.OFF)
                actions.updateRcloneFilenameEncoding(S3RcloneFilenameEncoding.BASE32768)
                actions.updateRcloneDirectoryNameEncryption(false)
                actions.updateRcloneDataEncryptionEnabled(false)
                actions.updateRcloneEncryptedSuffix("none")
                runCurrent()
                credentialRepository.setFieldStatus(
                    CredentialField.S3_ENCRYPTION_PASSWORD2,
                    StoredCredentialStatus.Present,
                )
                val viewModel = openSettings()
                viewModel.uiState.value.s3.providerSettings.enabled shouldBe true
                viewModel.uiState.value.s3.bucket shouldBe "vault"
                viewModel.uiState.value.s3.localSyncDirectory shouldBe "content://tree/primary%3AObsidian"
                viewModel.uiState.value.s3.pathStyle shouldBe S3PathStyle.PATH_STYLE
                viewModel.uiState.value.s3.encryptionMode shouldBe S3EncryptionMode.RCLONE_CRYPT
                viewModel.uiState.value.s3.rcloneFilenameEncryption shouldBe S3RcloneFilenameEncryption.OFF
                viewModel.uiState.value.s3.rcloneFilenameEncoding shouldBe S3RcloneFilenameEncoding.BASE32768
                viewModel.uiState.value.s3.rcloneDirectoryNameEncryption shouldBe false
                viewModel.uiState.value.s3.rcloneDataEncryptionEnabled shouldBe false
                viewModel.uiState.value.s3.rcloneEncryptedSuffix shouldBe "none"
                viewModel.uiState.value.s3.providerSettings
                    .credentials.statusFor(CredentialField.S3_ENCRYPTION_PASSWORD2) shouldBe
                    StoredCredentialStatus.Present
            }
        }
    }

    private fun TestScope.openSettings(): SettingsViewModel {
        val viewModel = screen { createViewModel() }
        backgroundScope.launch { viewModel.uiState.collect {} }
        runCurrent()
        return viewModel
    }

    private fun TestScope.createViewModel(): SettingsViewModel = SettingsViewModel(
        config = SettingsPreferences(
            current = testAppConfig(engine, appConfigRepository, fonts),
            repository = appConfigRepository,
            switchRoot = SwitchRootStorageUseCase(appConfigRepository, FakeWorkspaceMutationLease(engine), engine),
            snapshots = memoSnapshotPreferencesRepository,
            fonts = fonts,
            fontHost = testCustomFontHost(fonts),
            engine = engine,
            inbox = FakeSyncInboxRepository(),
        ),
        sync = SettingsSyncServices(
            credentials = credentialRepository,
            lan = shareServiceManager,
            git = GitSyncSettingsUseCase(git, policy, sync, GitRemoteUrlUseCase()),
            webDav = WebDavSyncSettingsUseCase(dav, policy, sync),
            s3 = S3SyncSettingsUseCase(s3, policy, sync),
        ),
        diagnostics = FakeEngineDiagnosticsRecorder(),
        migration = MigrationUseCase(
            repository = migrationRepository,
            workspaceStateResolver = FakeWorkspaceStateResolver(),
            archives = migrationRepository,
        ),
        appUpdateChecker =
        AppUpdateChecker(
            CheckAppUpdateUseCase(FakeAppUpdateRepository(), appRuntimeInfoRepository, appConfigRepository),
        ),
        version = GetCurrentAppBuildVersionUseCase(appRuntimeInfoRepository),
        appUpdateDownloadManager = updateDownloads(appUpdateDownloadRepository),
    )
}

private class FakeAppUpdateRepository(var latestRelease: LatestAppRelease? = null) : AppUpdateRepository {
    override suspend fun fetchLatestRelease(): LatestAppRelease = latestRelease
        ?: throw AppUpdateFetchException(AppUpdateFetchFailure.Network("no release staged"))
}
