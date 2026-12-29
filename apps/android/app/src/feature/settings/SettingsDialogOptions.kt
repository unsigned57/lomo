package com.lomo.app.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.model.WebDavProvider

data class SettingsDialogOptions(
    val themeModes: List<ThemeMode>,
    val filenameFormats: List<String>,
    val timestampFormats: List<String>,
    val gitSyncIntervals: List<String>,
    val snapshotRetentionCounts: List<Int>,
    val snapshotRetentionDays: List<Int>,
    val webDavProviders: List<WebDavProvider>,
    val s3PathStyles: List<S3PathStyle>,
    val s3EncryptionModes: List<S3EncryptionMode>,
    val s3RcloneFilenameEncryptions: List<S3RcloneFilenameEncryption>,
    val s3RcloneFilenameEncodings: List<S3RcloneFilenameEncoding>,
    val languageTag: String,
    val languageLabels: Map<String, String>,
    val themeModeLabels: Map<ThemeMode, String>,
    val gitSyncIntervalLabels: Map<String, String>,
    val webDavProviderLabels: Map<WebDavProvider, String>,
    val s3PathStyleLabels: Map<S3PathStyle, String>,
    val s3EncryptionModeLabels: Map<S3EncryptionMode, String>,
    val s3RcloneFilenameEncryptionLabels: Map<S3RcloneFilenameEncryption, String>,
    val s3RcloneFilenameEncodingLabels: Map<S3RcloneFilenameEncoding, String>,
)

@Composable
fun SettingsDialogHost(
    uiState: State<SettingsScreenUiState>,
    features: SettingsFeatures,
    dialogState: SettingsDialogState,
    options: SettingsDialogOptions,
    migrationPickers: MigrationPickerActions,
    onApplyLanguageTag: (String) -> Unit,
) {
    if (
        dialogState.showThemeDialog ||
        dialogState.showLanguageDialog ||
        dialogState.showCalendarHeatmapThresholdsDialog
    ) {
        DisplayPreferenceDialogs(
            uiState = uiState.value,
            displayFeature = features.display,
            dialogState = dialogState,
            options = options,
            onApplyLanguageTag = onApplyLanguageTag,
        )
    }
    if (dialogState.showFilenameDialog || dialogState.showTimestampDialog) {
        StoragePreferenceDialogs(
            uiState = uiState.value,
            storageFeature = features.storage,
            dialogState = dialogState,
            options = options,
        )
    }
    ShareCardPreferenceDialogs(
        shareCardFeature = features.shareCard,
        dialogState = dialogState,
    )
    if (
        dialogState.showMemoSnapshotCountDialog ||
        dialogState.showMemoSnapshotAgeDialog ||
        dialogState.pendingSnapshotDisableTarget != null
    ) {
        SnapshotPreferenceDialogs(
            uiState = uiState.value,
            features = features,
            dialogState = dialogState,
            options = options,
        )
    }
    MigrationPreferenceDialogs(
        dialogState = dialogState,
        migrationPickers = migrationPickers,
    )
    LanShareDialogs(
        features = features,
        dialogState = dialogState,
    )
    if (dialogState.activeProviderDialogRoute != null) {
        ProviderSettingsDialogs(
            uiState = uiState.value,
            features = features,
            dialogState = dialogState,
            options = options,
        )
    }
}
