package com.lomo.app.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.update.AppUpdateChecker
import com.lomo.app.feature.update.AppUpdateDownloadManager
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.usecase.GetCurrentAppBuildVersionUseCase
import com.lomo.domain.usecase.MigrationUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

class SettingsViewModel(
    config: SettingsPreferences,
    sync: SettingsSyncServices,
    diagnostics: EngineDiagnosticsRecorder,
    migration: MigrationUseCase,
    appUpdateChecker: AppUpdateChecker,
    version: GetCurrentAppBuildVersionUseCase,
    appUpdateDownloadManager: AppUpdateDownloadManager,
) : ViewModel() {
    private val operationError = MutableStateFlow<SettingsOperationError?>(null)
    private val credentials = SettingsCredentialCoordinator(sync.credentials) { operationError.value = it }
    private val lan = SettingsLanShareCoordinator(sync.lan, viewModelScope)
    private val git = SettingsGitCoordinator(sync.git, credentials, viewModelScope)
    private val dav = SettingsWebDavCoordinator(sync.webDav, credentials, viewModelScope)
    private val s3 = SettingsS3Coordinator(sync.s3, credentials, viewModelScope)
    private val errorMapper = SettingsOperationErrorMapper(diagnostics)
    private val operations = SettingsOperations(viewModelScope) { operationError.value = it }
    private val screen = SettingsStateProvider(
        config,
        lan,
        git,
        dav,
        s3,
        operationError,
        viewModelScope,
    )

    val uiState: StateFlow<SettingsScreenUiState> =
        screen.changes.stateIn(viewModelScope, appWhileSubscribed(), screen.initial)

    val features = SettingsFeatures(
        storage = SettingsStorageActions(
            viewModelScope,
            config.repository,
            config.switchRoot,
            config.inbox,
            config.engine.mount,
        ) {
            operationError.value = errorMapper.workspace(it)
        },
        display = SettingsDisplayActions(viewModelScope, config.repository, config.fonts, config.fontHost),
        shareCard = SettingsShareCardActions(viewModelScope, config.repository),
        snapshot = SettingsSnapshotActions(viewModelScope, config.snapshots),
        interaction = SettingsInteractionActions(viewModelScope, config.repository),
        system = SettingsSystemActions(
            viewModelScope,
            config.repository,
            appUpdateChecker,
            version,
            appUpdateDownloadManager,
        ),
        migration = SettingsMigrationActions(
            scope = viewModelScope,
            migration = migration,
            errorMapper = errorMapper,
        ),
        lanShare = LanShareSettingsActions(operations, lan, errorMapper),
        git = GitSettingsActions(operations, git),
        webDav = WebDavSettingsActions(operations, dav),
        s3 = S3SettingsActions(operations, s3),
    )

    fun clearOperationError() {
        operationError.value = null
    }
}
