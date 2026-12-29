package com.lomo.app.feature.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.lomo.app.R
import com.lomo.app.feature.common.failureExplanation
import com.lomo.app.feature.common.recordApplicationFailure
import com.lomo.app.feature.common.toUserMessage
import com.lomo.domain.model.EngineCommandFailure
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.MAX_ARCHIVE_YEAR
import com.lomo.domain.model.SealedBackup
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.WorkspaceFailureStage
import com.lomo.domain.model.contentTreeUrisMatch
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun rememberStoragePickerActions(
    storageFeature: SettingsStorageActions,
    s3Feature: S3SettingsActions,
    snackbarHostState: SnackbarHostState,
): StoragePickerActions {
    @Composable
    fun picker(area: StorageArea) = rememberTreePickerAction(
        onUriSelected = { storageFeature.updateDirectory(StorageAreaUpdate(area, StorageLocation(it))) },
        snackbarHostState = snackbarHostState,
    )
    val openRoot = picker(StorageArea.ROOT)
    val openImage = picker(StorageArea.IMAGE)
    val openVoice = picker(StorageArea.VOICE)
    val openSyncInbox = picker(StorageArea.SYNC_INBOX)
    val openS3LocalSyncDirectory = rememberTreePickerAction(s3Feature.updateLocalSyncDirectory, snackbarHostState)
    return remember(openRoot, openImage, openVoice, openSyncInbox, openS3LocalSyncDirectory) {
        StoragePickerActions(
            openRoot = openRoot,
            openImage = openImage,
            openVoice = openVoice,
            openSyncInbox = openSyncInbox,
            openS3LocalSyncDirectory = openS3LocalSyncDirectory,
        )
    }
}

@Composable
private fun rememberTreePickerAction(
    onUriSelected: (String) -> Unit,
    snackbarHostState: SnackbarHostState,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diagnostics = koinInject<EngineDiagnosticsRecorder>()
    val grantFailureMessage = stringResource(R.string.failure_workspace_grant)
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            runCatching {
                persistTreePermission(context, uri)
                onUriSelected(uri.toString())
            }.onFailure { throwable ->
                diagnostics.recordApplicationFailure("settings.directory_picker", throwable)
                scope.launch {
                    snackbarHostState.showSnackbar(
                        throwable.toUserMessage(grantFailureMessage),
                    )
                }
            }
        }
    return remember(launcher) { { launcher.launch(null) } }
}

@Composable
internal fun rememberMigrationPickerActions(
    migrationFeature: SettingsMigrationActions,
    snackbarHostState: SnackbarHostState,
    unknownErrorMessage: String,
): MigrationPickerActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val exportSettingsPassword = remember { mutableStateOf("") }
    val importSettingsPassword = remember { mutableStateOf("") }
    val pendingRestore = rememberSaveable { mutableStateOf<String?>(null) }
    val restoreFolderLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            pendingRestore.value = uri?.toString()
        }
    pendingRestore.value?.let { treeUri ->
        AlertDialog(
            onDismissRequest = { pendingRestore.value = null },
            title = { Text(stringResource(R.string.settings_migration_restore_title)) },
            text = { Text(stringResource(R.string.settings_migration_restore_confirmation)) },
            confirmButton = {
                LomoTextButton(onClick = {
                    pendingRestore.value = null
                    migrationFeature.restoreWorkspaceFolder(treeUri)
                }) { Text(stringResource(R.string.settings_migration_restore_title)) }
            },
            dismissButton = {
                LomoTextButton(
                    onClick = { pendingRestore.value = null },
                ) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    val openNotesArchiveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            migrationFeature.importNotesArchive {
                context.contentResolver.openInputStream(uri)
            }
        }
    val createSettingsLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            migrationFeature.exportEncryptedSettings(
                password = exportSettingsPassword.value,
                openOutput = { context.contentResolver.openOutputStream(uri) },
            )
        }
    val openSettingsLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            migrationFeature.importEncryptedSettings(
                password = importSettingsPassword.value,
                openInput = { context.contentResolver.openInputStream(uri) },
            )
        }
    val exportNotesArchive = rememberFullArchivePicker(migrationFeature)
    val exportIncrementalArchive = rememberIncrementalArchivePicker(migrationFeature)
    return remember(
        exportNotesArchive,
        exportIncrementalArchive,
        restoreFolderLauncher,
        openNotesArchiveLauncher,
        createSettingsLauncher,
        openSettingsLauncher,
        scope,
        snackbarHostState,
        unknownErrorMessage,
    ) {
        val showError: (Throwable) -> Unit = { throwable ->
            scope.launch { snackbarHostState.showSnackbar(throwable.toUserMessage(unknownErrorMessage)) }
        }
        MigrationPickerActions(
            exportNotesArchive = exportNotesArchive,
            exportIncrementalArchive = exportIncrementalArchive,
            importNotesArchive = { restoreFolderLauncher.launch(null) },
            importLegacyNotesArchive = {
                runCatching {
                    openNotesArchiveLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                }.onFailure(showError)
            },
            exportEncryptedSettings = { password ->
                exportSettingsPassword.value = password
                runCatching { createSettingsLauncher.launch("lomo-settings.json") }.onFailure(showError)
            },
            importEncryptedSettings = { password ->
                importSettingsPassword.value = password
                runCatching {
                    openSettingsLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
                }.onFailure(showError)
            },
        )
    }
}

@Composable
private fun rememberFullArchivePicker(migration: SettingsMigrationActions): () -> Unit {
    val choosingOptions = rememberSaveable { mutableStateOf(false) }
    val compressText = rememberSaveable { mutableStateOf(false) }
    val output = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) migration.backupWorkspaceFolder(uri.toString(), compressText.value)
    }
    if (choosingOptions.value) {
        AlertDialog(
            onDismissRequest = { choosingOptions.value = false },
            title = { Text(stringResource(R.string.settings_migration_export_notes)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall)) {
                    Text(
                        text = stringResource(R.string.settings_migration_export_notes_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ArchiveTextCompressionOption(compressText.value) { compressText.value = it }
                }
            },
            confirmButton = {
                LomoTextButton(
                    onClick = {
                        choosingOptions.value = false
                        output.launch(null)
                    },
                ) { Text(stringResource(R.string.settings_migration_incremental_destination)) }
            },
            dismissButton = {
                LomoTextButton(
                    onClick = { choosingOptions.value = false },
                ) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    return remember(choosingOptions) { { choosingOptions.value = true } }
}

@Composable
private fun rememberIncrementalArchivePicker(migration: SettingsMigrationActions): () -> Unit {
    val previous = rememberSaveable { mutableStateOf<String?>(null) }
    val yearsText = rememberSaveable { mutableStateOf("") }
    val editingYears = rememberSaveable { mutableStateOf(false) }
    val compressText = rememberSaveable { mutableStateOf(false) }
    val output = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val source = previous.value
        val years = parseSealedYears(yearsText.value)
        previous.value = null
        if (uri != null && source != null && years != null) {
            migration.backupWorkspaceFolder(uri.toString(), compressText.value, SealedBackup(source, years))
        }
    }
    val prior = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        previous.value = uri?.toString()
        editingYears.value = uri != null
    }
    if (editingYears.value) {
        val enabled = parseSealedYears(yearsText.value) != null
        val showError = yearsText.value.isNotBlank() && !enabled
        AlertDialog(
            onDismissRequest = { editingYears.value = false },
            title = { Text(stringResource(R.string.settings_migration_incremental_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall)) {
                    OutlinedTextField(
                        value = yearsText.value,
                        onValueChange = { yearsText.value = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        isError = showError,
                        label = { Text(stringResource(R.string.settings_migration_incremental_years)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    if (showError) {
                                        R.string.settings_migration_incremental_years_error
                                    } else {
                                        R.string.settings_migration_incremental_years_help
                                    },
                                ),
                            )
                        },
                    )
                    ArchiveTextCompressionOption(compressText.value) { compressText.value = it }
                }
            },
            confirmButton = {
                LomoTextButton(
                    enabled = enabled,
                    onClick = {
                        editingYears.value = false
                        output.launch(null)
                    },
                ) { Text(stringResource(R.string.settings_migration_incremental_destination)) }
            },
            dismissButton = {
                LomoTextButton(
                    onClick = { editingYears.value = false },
                ) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    return remember(prior) { { prior.launch(null) } }
}

@Composable
private fun ArchiveTextCompressionOption(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val haptic = LocalAppHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(AppShapes.Small)
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = { next ->
                    haptic.light()
                    onCheckedChange(next)
                },
            )
            .padding(vertical = AppSpacing.Small, horizontal = AppSpacing.ExtraSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(
            text = stringResource(R.string.settings_migration_archive_compress_text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun parseSealedYears(text: String): List<UShort>? {
    val years = mutableSetOf<UShort>()
    for (value in text.split(',', '，')) {
        val year = value.trim().toUShortOrNull() ?: return null
        if (year.toInt() !in 1..MAX_ARCHIVE_YEAR) return null
        years += year
    }
    return years.sorted()
}

internal fun persistTreePermission(context: Context, uri: Uri) {
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    try {
        context.contentResolver.takePersistableUriPermission(uri, flags)
        val persisted = context.contentResolver.persistedUriPermissions.any { permission ->
            persistedTreeMatches(permission.uri, uri) &&
                permission.isReadPermission &&
                permission.isWritePermission
        }
        if (!persisted) throw missingPersistedTreeGrant()
    } catch (error: SecurityException) {
        throw missingPersistedTreeGrant(error)
    }
}

private fun missingPersistedTreeGrant(cause: SecurityException? = null): EngineCommandFailureException =
    EngineCommandFailureException(
        EngineCommandFailure(
            category = EngineFailureCategory.PERMISSION,
            code = "saf_grant_not_persisted",
            retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
            operationId = null,
            jobId = null,
            diagnostic = "Android did not persist the selected directory's read/write grant",
            workspaceStage = WorkspaceFailureStage.GRANT,
        ),
        cause,
    )

private fun persistedTreeMatches(persistedUri: Uri, requestedUri: Uri): Boolean =
    persistedUri == requestedUri || contentTreeUrisMatch(persistedUri.toString(), requestedUri.toString())

@Composable
internal fun HandleSettingsOperationError(
    operationError: SettingsOperationError?,
    snackbarHostState: SnackbarHostState,
    messages: SettingsMessages,
    onClearOperationError: () -> Unit,
) {
    val localizedMessage =
        when (val error = operationError) {
            is SettingsOperationError.GitSync ->
                SettingsErrorPresenter.syncErrorMessage(SyncBackendType.GIT, error.code.name, error.detail)

            is SettingsOperationError.Message -> {
                val code = error.workspaceFailureCode
                if (code == null) {
                    error.text
                } else {
                    stringResource(
                        R.string.failure_with_code,
                        failureExplanation(code) ?: stringResource(R.string.failure_workspace_update),
                        code,
                    )
                }
            }

            is SettingsOperationError.WebDavSync ->
                SettingsErrorPresenter.syncErrorMessage(SyncBackendType.WEBDAV, error.code.name, error.detail)

            null -> null
        }
    LaunchedEffect(operationError) {
        operationError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(localizedMessage ?: messages.unknownErrorMessage)
        onClearOperationError()
    }
}
