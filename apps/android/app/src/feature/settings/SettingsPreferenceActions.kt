package com.lomo.app.feature.settings

import androidx.compose.ui.text.font.FontFamily
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.toUserMessage
import com.lomo.app.feature.preferences.CustomFontHost
import com.lomo.app.feature.preferences.CustomFontStatus
import com.lomo.app.feature.update.AppUpdateChecker
import com.lomo.app.feature.update.AppUpdateDownloadManager
import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.AppUpdateCheckOutcome
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.CustomFontImportResult
import com.lomo.domain.model.CustomFontSource
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.QuickBallAction
import com.lomo.domain.model.QuickBallGesture
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceFailureStage
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.CustomFontStore
import com.lomo.domain.repository.DisplayPreferencesRepository
import com.lomo.domain.repository.MemoSnapshotPreferencesRepository
import com.lomo.domain.repository.SecurityPreferencesRepository
import com.lomo.domain.repository.ShareCardPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.usecase.GetCurrentAppBuildVersionUseCase
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface WorkspaceRootOperationState {
    data object Idle : WorkspaceRootOperationState

    data object Switching : WorkspaceRootOperationState

    data object Indexing : WorkspaceRootOperationState

    data class Failed(val reasonCode: String, val stage: WorkspaceFailureStage?, val retryTarget: StorageLocation?) :
        WorkspaceRootOperationState
}

class SettingsStorageActions(
    private val scope: CoroutineScope,
    private val repository: AppConfigRepository,
    private val switchRoot: SwitchRootStorageUseCase,
    private val inbox: SyncInboxRepository,
    mount: StateFlow<WorkspaceMount>,
    private val onError: (Throwable) -> Unit,
) {
    /**
     * Admitted directory commands by area, one entry per command. Every directory command is
     * serialized behind the same workspace transition, so a later pick can wait for an earlier
     * one; each area stays pending until its own command finishes.
     */
    private val directoryCommandsInFlight = MutableStateFlow<List<StorageArea>>(emptyList())
    val rootOperationState: StateFlow<WorkspaceRootOperationState> =
        combine(directoryCommandsInFlight, mount) { commands, current ->
            workspaceRootOperationState(commands.isNotEmpty(), current)
        }.stateIn(
            scope = scope,
            started = appWhileSubscribed(),
            initialValue = workspaceRootOperationState(false, mount.value),
        )

    /** Image/voice areas whose picked directory is admitted but not yet committed or failed. */
    val pendingMediaAreas: StateFlow<Set<StorageArea>> =
        directoryCommandsInFlight
            .map { commands -> commands.toSet() - StorageArea.ROOT }
            .stateIn(scope = scope, started = appWhileSubscribed(), initialValue = emptySet())

    fun updateDirectory(update: StorageAreaUpdate) {
        if (update.area == StorageArea.SYNC_INBOX) {
            launchUpdate {
                repository.applyLocation(update)
                inbox.ensureDirectoryStructure()
            }
            return
        }
        directoryCommandsInFlight.update { it + update.area }
        // Enter the journaled switch before returning to the picker, even on immediate navigation.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                performStorageUpdate(onError) {
                    if (update.area == StorageArea.ROOT) {
                        switchRoot.updateRootLocation(requireNotNull(update.location))
                    } else {
                        switchRoot.updateMediaLocation(update)
                    }
                }
            } finally {
                directoryCommandsInFlight.update { it - update.area }
            }
        }
    }

    fun updateSyncInboxEnabled(enabled: Boolean) {
        launchUpdate { repository.setSyncInboxEnabled(enabled) }
    }

    fun updateStorageFilenameFormat(format: String) {
        launchUpdate { repository.setStorageFilenameFormat(format) }
    }

    fun updateStorageTimestampFormat(format: String) {
        launchUpdate { repository.setStorageTimestampFormat(format) }
    }

    private val launchUpdate: (suspend () -> Unit) -> Unit = { operation ->
        scope.launch { performStorageUpdate(onError, operation) }
    }
}

private fun workspaceRootOperationState(commandInFlight: Boolean, mount: WorkspaceMount): WorkspaceRootOperationState {
    val readiness = mount.readiness
    return when {
        readiness is EngineReadiness.Opening || mount.freshness is ProjectionFreshness.Revalidating ->
            WorkspaceRootOperationState.Indexing

        commandInFlight -> WorkspaceRootOperationState.Switching

        readiness is EngineReadiness.ReadOnlyRecovery ->
            WorkspaceRootOperationState.Failed(
                readiness.code,
                readiness.workspaceStage,
                readiness.retryLocation ?: mount.location,
            )

        else -> WorkspaceRootOperationState.Idle
    }
}

private suspend fun performStorageUpdate(onError: (Throwable) -> Unit, operation: suspend () -> Unit) {
    try {
        operation()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        onError(error)
    }
}

private fun <T> CoroutineScope.savePreference(write: suspend (T) -> Unit): (T) -> Unit = { value ->
    launch { write(value) }
}

enum class CustomFontDeletion { REMOVED, SELECTION_RESET }

class SettingsDisplayActions(
    private val scope: CoroutineScope,
    private val preferences: DisplayPreferencesRepository,
    private val fonts: CustomFontStore,
    customFontHost: CustomFontHost,
) {
    val updateThemeMode = scope.savePreference(preferences::setThemeMode)
    val updateCalendarHeatmapThresholds = scope.savePreference(preferences::setCalendarHeatmapThresholds)
    val updateColorSource = scope.savePreference(preferences::setColorSource)
    val updatePureBlackDark = scope.savePreference(preferences::setPureBlackDarkEnabled)
    val updateContrastLevel = scope.savePreference(preferences::setContrastLevel)
    val updateFontPreference = scope.savePreference(preferences::setFontPreference)
    val updateTypographyFontSizeScale = scope.savePreference(preferences::setFontSizeScale)
    val updateTypographyLineHeightScale = scope.savePreference(preferences::setLineHeightScale)
    val updateTypographyLetterSpacingScale = scope.savePreference(preferences::setLetterSpacingScale)
    val updateTypographyParagraphSpacingScale = scope.savePreference(preferences::setParagraphSpacingScale)

    fun importCustomFont(
        source: CustomFontSource,
        originalFileName: String,
        onResult: (CustomFontImportResult) -> Unit = {},
    ) {
        scope.launch {
            val result = fonts.importFont(source, originalFileName)
            onResult(result)
        }
    }

    /** Preview family for one stored font — resolved off-composition through the shared host. */
    val previewFontFamily: suspend (String) -> FontFamily = customFontHost::familyFor
    val previewVariableFontFamily: suspend (String, Map<String, Float>) -> FontFamily = customFontHost::familyForPreview

    /**
     * Selected custom font health, re-evaluated whenever the selection or the stored font set
     * changes (import, delete, external file loss). A selected font whose file went missing or no
     * longer parses reports [CustomFontStatus.MISSING] — the explicit problem state the settings
     * surface renders instead of silently falling back to the system font.
     */
    val customFontStatus: StateFlow<CustomFontStatus> =
        combine(
            preferences.getFontPreference(),
            fonts.observeFonts(),
        ) { preference, _ ->
            when {
                preference !is FontPreference.UserImported -> CustomFontStatus.NONE_SELECTED
                customFontHost.familyOrNull(preference) == null -> CustomFontStatus.MISSING
                else -> CustomFontStatus.READY
            }
        }.stateIn(scope, appWhileSubscribed(), CustomFontStatus.NONE_SELECTED)

    fun deleteCustomFont(id: String, onResult: (CustomFontDeletion) -> Unit = {}) {
        scope.launch {
            val selected = (preferences.getFontPreference().first() as? FontPreference.UserImported)?.id == id
            fonts.deleteFont(id)
            if (selected) {
                preferences.setFontPreference(FontPreference.SystemDefault)
                onResult(CustomFontDeletion.SELECTION_RESET)
            } else {
                onResult(CustomFontDeletion.REMOVED)
            }
        }
    }
}

class SettingsShareCardActions(scope: CoroutineScope, preferences: ShareCardPreferencesRepository) {
    val updateShareCardShowTime = scope.savePreference(preferences::setShareCardShowTime)
    val updateShareCardShowBrand = scope.savePreference(preferences::setShareCardShowBrand)
    val updateShareCardSignatureText = scope.savePreference(preferences::setShareCardSignatureText)
}

class SettingsSnapshotActions(scope: CoroutineScope, preferences: MemoSnapshotPreferencesRepository) {
    val updateMemoSnapshotsEnabled = scope.savePreference(preferences::setMemoSnapshotsEnabled)
    val updateMemoSnapshotMaxCount = scope.savePreference(preferences::setMemoSnapshotMaxCount)
    val updateMemoSnapshotMaxAgeDays = scope.savePreference(preferences::setMemoSnapshotMaxAgeDays)
}

class SettingsInteractionActions(scope: CoroutineScope, preferences: AppConfigRepository) {
    val updateQuickBallAction: suspend (QuickBallGesture, QuickBallAction) -> Unit = preferences::setQuickBallAction
    val resetQuickBallConfig: suspend () -> Unit = preferences::resetQuickBallConfig
    val updateHapticFeedback = scope.savePreference(preferences::setHapticFeedbackEnabled)
    val updateShowInputHints = scope.savePreference(preferences::setShowInputHintsEnabled)
    val updateDoubleTapEditEnabled = scope.savePreference(preferences::setDoubleTapEditEnabled)
    val updateFreeTextCopyEnabled = scope.savePreference(preferences::setFreeTextCopyEnabled)
    val updateQuickSaveOnBackEnabled = scope.savePreference(preferences::setQuickSaveOnBackEnabled)
    val updateScrollbarEnabled = scope.savePreference(preferences::setScrollbarEnabled)
    val updateAutoOpenInputOnForeground = scope.savePreference(preferences::setAutoOpenInputOnForegroundEnabled)
    val updateAppLockEnabled = scope.savePreference(preferences::setAppLockEnabled)
}

class SettingsSystemActions(
    private val scope: CoroutineScope,
    preferences: SecurityPreferencesRepository,
    private val appUpdateChecker: AppUpdateChecker,
    version: GetCurrentAppBuildVersionUseCase,
    private val appUpdateDownloadManager: AppUpdateDownloadManager,
) {
    private val _currentVersion = MutableStateFlow("")
    val currentVersion: StateFlow<String> = _currentVersion.asStateFlow()

    private val _manualUpdateState = MutableStateFlow<SettingsManualUpdateState>(SettingsManualUpdateState.Idle)
    val manualUpdateState: StateFlow<SettingsManualUpdateState> = _manualUpdateState.asStateFlow()
    private val _debugPreviewDialogState = MutableStateFlow<AppUpdateInfo?>(null)
    val debugPreviewDialogState: StateFlow<AppUpdateInfo?> = _debugPreviewDialogState.asStateFlow()
    private var debugPreviewJob: Job? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            _currentVersion.value = version.versionName()
        }
    }

    val updateCheckUpdatesOnStartup = scope.savePreference(preferences::setCheckUpdatesOnStartup)

    fun checkForUpdatesManually() {
        if (_manualUpdateState.value is SettingsManualUpdateState.Checking) {
            return
        }
        _manualUpdateState.value = SettingsManualUpdateState.Checking
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            _manualUpdateState.value =
                runSuspendCatching { appUpdateChecker.checkForManualUpdate() }
                    .fold(
                        onSuccess = { outcome ->
                            when (outcome) {
                                is AppUpdateCheckOutcome.Available ->
                                    SettingsManualUpdateState.UpdateAvailable(
                                        dialogState = outcome.update,
                                    )

                                AppUpdateCheckOutcome.UpToDate -> SettingsManualUpdateState.UpToDate

                                is AppUpdateCheckOutcome.Failed ->
                                    SettingsManualUpdateState.Error(outcome.failure.diagnostic)
                            }
                        },
                        onFailure = { throwable ->
                            SettingsManualUpdateState.Error(throwable.toUserMessage())
                        },
                    )
        }
    }

    fun startInAppUpdate(dialogState: AppUpdateInfo) {
        appUpdateDownloadManager.start(dialogState)
    }

    fun openDebugLatestReleasePreview() {
        if (debugPreviewJob?.isActive == true) {
            return
        }
        debugPreviewJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                runSuspendCatching { appUpdateChecker.getLatestReleaseForDebugPreview() }
                    .fold(
                        onSuccess = { outcome ->
                            when (outcome) {
                                is AppUpdateCheckOutcome.Available ->
                                    _debugPreviewDialogState.value = outcome.update

                                AppUpdateCheckOutcome.UpToDate ->
                                    _manualUpdateState.value = SettingsManualUpdateState.UpToDate

                                is AppUpdateCheckOutcome.Failed ->
                                    _manualUpdateState.value =
                                        SettingsManualUpdateState.Error(outcome.failure.diagnostic)
                            }
                        },
                        onFailure = { throwable ->
                            _manualUpdateState.value = SettingsManualUpdateState.Error(throwable.toUserMessage())
                        },
                    )
            }.also { launchedJob ->
                launchedJob.invokeOnCompletion {
                    debugPreviewJob = null
                }
            }
    }

    fun consumeDebugPreviewDialog() {
        _debugPreviewDialogState.value = null
    }
}

sealed interface SettingsManualUpdateState {
    data object Idle : SettingsManualUpdateState

    data object Checking : SettingsManualUpdateState

    data class UpdateAvailable(val dialogState: AppUpdateInfo) : SettingsManualUpdateState

    data object UpToDate : SettingsManualUpdateState

    data class Error(val message: String?) : SettingsManualUpdateState
}
