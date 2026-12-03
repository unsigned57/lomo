package com.lomo.app.feature.settings

import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.SealedBackup
import com.lomo.domain.usecase.ExportEncryptedSettingsUseCase
import com.lomo.domain.usecase.ImportAllNotesArchiveUseCase
import com.lomo.domain.usecase.ImportEncryptedSettingsUseCase
import com.lomo.domain.usecase.MigrationArchiveSummary
import com.lomo.domain.usecase.MigrationSettingsSummary
import com.lomo.domain.usecase.WorkspaceArchiveUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream

enum class SettingsMigrationOperationKind {
    EXPORT_NOTES,
    IMPORT_NOTES,
    EXPORT_SETTINGS,
    IMPORT_SETTINGS,
}

sealed interface SettingsMigrationOperationState {
    data object Idle : SettingsMigrationOperationState

    data class Running(val kind: SettingsMigrationOperationKind) : SettingsMigrationOperationState

    data class Success(
        val kind: SettingsMigrationOperationKind,
        val summary: MigrationArchiveSummary = MigrationArchiveSummary(),
        val settingsSummary: MigrationSettingsSummary = MigrationSettingsSummary(),
    ) : SettingsMigrationOperationState

    data class Error(val kind: SettingsMigrationOperationKind, val code: String) : SettingsMigrationOperationState
}

class SettingsMigrationFeatureViewModel(
    private val scope: CoroutineScope,
    private val importAllNotesArchiveUseCase: ImportAllNotesArchiveUseCase,
    private val exportEncryptedSettingsUseCase: ExportEncryptedSettingsUseCase,
    private val importEncryptedSettingsUseCase: ImportEncryptedSettingsUseCase,
    private val errorMapper: SettingsOperationErrorMapper,
) {
    private val _operationState =
        MutableStateFlow<SettingsMigrationOperationState>(SettingsMigrationOperationState.Idle)
    val operationState: StateFlow<SettingsMigrationOperationState> = _operationState.asStateFlow()

    fun importNotesArchive(openInput: () -> InputStream?) {
        runMigration(SettingsMigrationOperationKind.IMPORT_NOTES) {
            val summary =
                (openInput() ?: throw FileNotFoundException("Unable to open import file")).use { input ->
                    importAllNotesArchiveUseCase(input)
                }
            SettingsMigrationOperationState.Success(
                kind = SettingsMigrationOperationKind.IMPORT_NOTES,
                summary = summary,
            )
        }
    }

    fun backupWorkspaceFolder(
        archives: WorkspaceArchiveUseCase,
        treeUri: String,
        compressText: Boolean,
        sealed: SealedBackup? = null,
    ) {
        runMigration(SettingsMigrationOperationKind.EXPORT_NOTES) {
            SettingsMigrationOperationState.Success(
                kind = SettingsMigrationOperationKind.EXPORT_NOTES,
                summary = archives.backup(treeUri, sealed, compressText),
            )
        }
    }

    fun restoreWorkspaceFolder(archives: WorkspaceArchiveUseCase, treeUri: String) {
        runMigration(SettingsMigrationOperationKind.IMPORT_NOTES) {
            SettingsMigrationOperationState.Success(
                kind = SettingsMigrationOperationKind.IMPORT_NOTES,
                summary = archives.restore(treeUri),
            )
        }
    }

    fun exportEncryptedSettings(password: String, openOutput: () -> OutputStream?) {
        runMigration(SettingsMigrationOperationKind.EXPORT_SETTINGS) {
            val summary =
                (openOutput() ?: throw FileNotFoundException("Unable to open settings export file")).use { output ->
                    exportEncryptedSettingsUseCase(output, password)
                }
            SettingsMigrationOperationState.Success(
                kind = SettingsMigrationOperationKind.EXPORT_SETTINGS,
                settingsSummary = summary,
            )
        }
    }

    fun importEncryptedSettings(password: String, openInput: () -> InputStream?) {
        runMigration(SettingsMigrationOperationKind.IMPORT_SETTINGS) {
            val summary =
                (openInput() ?: throw FileNotFoundException("Unable to open settings import file")).use { input ->
                    importEncryptedSettingsUseCase(input, password)
                }
            SettingsMigrationOperationState.Success(
                kind = SettingsMigrationOperationKind.IMPORT_SETTINGS,
                settingsSummary = summary,
            )
        }
    }

    fun clearOperationState() {
        _operationState.value = SettingsMigrationOperationState.Idle
    }

    private fun runMigration(
        kind: SettingsMigrationOperationKind,
        block: suspend () -> SettingsMigrationOperationState.Success,
    ) {
        _operationState.value = SettingsMigrationOperationState.Running(kind)
        scope.launch {
            _operationState.value =
                runSuspendCatching { block() }
                    .getOrElse { throwable ->
                        SettingsMigrationOperationState.Error(
                            kind = kind,
                            code = errorMapper.migration(kind, throwable),
                        )
                    }
        }.invokeOnCompletion { cause ->
            // A cancelled operation is neither success nor error: release the Running state
            // so cancellation never leaves the UI pinned mid-flight. Cancellation still
            // propagates — the launch completes cancelled as before.
            if (cause is CancellationException) {
                _operationState.value = SettingsMigrationOperationState.Idle
            }
        }
    }
}
