package com.lomo.app.feature.settings

import androidx.activity.compose.PredictiveBackHandler
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.togetherWith
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.AppBuildInfo
import com.lomo.app.R
import com.lomo.app.feature.update.LomoAppUpdateDialog
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.model.SnapshotPreferenceOptions
import com.lomo.domain.model.StorageFilenameFormats
import com.lomo.domain.model.StorageTimestampFormats
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.model.WebDavProvider
import com.lomo.ui.component.navigation.predictiveBackProgress
import kotlinx.coroutines.flow.map

private const val SYSTEM_LANGUAGE_TAG = "system"
private const val ENGLISH_LANGUAGE_TAG = "en"
private const val SIMPLIFIED_CHINESE_LANGUAGE_TAG = "zh-CN"
private const val HANS_CHINESE_LANGUAGE_TAG = "zh-Hans-CN"
internal const val GITHUB_URL = "https://github.com/unsigned57/lomo"

private val GitSyncIntervalOptions = listOf("30min", "1h", "6h", "12h", "24h")

data class SettingsMessages(
    val unknownErrorMessage: String,
    val gitConflictSummary: String,
    val gitDirectPathRequired: String,
)

data class SettingsResources(
    val currentLanguageTag: String,
    val dialogOptions: SettingsDialogOptions,
    val messages: SettingsMessages,
)

data class SettingsFeatures(
    val storage: SettingsStorageActions,
    val display: SettingsDisplayActions,
    val shareCard: SettingsShareCardActions,
    val snapshot: SettingsSnapshotActions,
    val interaction: SettingsInteractionActions,
    val system: SettingsSystemActions,
    val migration: SettingsMigrationActions,
    val lanShare: LanShareSettingsActions,
    val git: GitSettingsActions,
    val webDav: WebDavSettingsActions,
    val s3: S3SettingsActions,
)

data class StoragePickerActions(
    val openRoot: () -> Unit,
    val openImage: () -> Unit,
    val openVoice: () -> Unit,
    val openSyncInbox: () -> Unit,
    val openS3LocalSyncDirectory: () -> Unit,
)

data class MigrationPickerActions(
    val exportNotesArchive: () -> Unit,
    val importNotesArchive: () -> Unit,
    val exportEncryptedSettings: (String) -> Unit,
    val importEncryptedSettings: (String) -> Unit,
    val importLegacyNotesArchive: (() -> Unit)? = null,
    val exportIncrementalArchive: (() -> Unit)? = null,
)

@Composable
fun SettingsScreen(
    onBackClick: () -> Unit,
    onNavigateToSyncCenter: (() -> Unit)? = null,
    onNavigateToWorkspaceMirror: (() -> Unit)? = null,
    viewModel: SettingsViewModel = injectedKoinViewModel(),
) {
    val appContext = LocalContext.current.applicationContext
    val uiState = viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val dialogState = rememberSettingsDialogState()
    var activeUpdateDialogState by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var lastShownUpdateDialogKey by remember { mutableStateOf<String?>(null) }
    val resources = settingsResources()
    val features = viewModel.features
    val currentVersion by features.system.currentVersion.collectAsStateWithLifecycle()
    val isDebuggable = AppBuildInfo.isDebuggable(appContext)
    val manualUpdateState by features.system.manualUpdateState.collectAsStateWithLifecycle()
    val debugPreviewDialogState by features.system.debugPreviewDialogState.collectAsStateWithLifecycle()
    val migrationOperationState by features.migration.operationState.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val storagePickers =
        rememberStoragePickerActions(
            storageFeature = features.storage,
            s3Feature = features.s3,
            snackbarHostState = snackbarHostState,
        )
    val migrationPickers =
        rememberMigrationPickerActions(
            migrationFeature = features.migration,
            snackbarHostState = snackbarHostState,
            unknownErrorMessage = resources.messages.unknownErrorMessage,
        )

    HandleSettingsUpdateDialogs(
        manualUpdateState = manualUpdateState,
        debugPreviewDialogState = debugPreviewDialogState,
        lastShownUpdateDialogKey = lastShownUpdateDialogKey,
        onLastShownUpdateDialogKeyChange = { lastShownUpdateDialogKey = it },
        onActiveUpdateDialogStateChange = { activeUpdateDialogState = it },
        onConsumeDebugPreviewDialog = features.system::consumeDebugPreviewDialog,
    )
    HandleMigrationOperationState(
        operationState = migrationOperationState,
        snackbarHostState = snackbarHostState,
        onClearOperationState = features.migration::clearOperationState,
    )
    HandleSettingsOperationError(
        operationError = uiState.section { it.operationError },
        snackbarHostState = snackbarHostState,
        messages = resources.messages,
        onClearOperationError = viewModel::clearOperationError,
    )

    SettingsSubPagesAnimatedContent(
        uiState = uiState,
        dialogState = dialogState,
        features = features,
        resources = resources,
        storagePickers = storagePickers,
        migrationPickers = migrationPickers,
        snackbarHostState = snackbarHostState,
        currentVersion = currentVersion,
        isDebuggable = isDebuggable,
        manualUpdateState = manualUpdateState,
        onBackClick = onBackClick,
        onOpenAvailableUpdateDialog = { activeUpdateDialogState = it },
        onOpenSyncCenter = onNavigateToSyncCenter,
        onOpenWorkspaceMirror = onNavigateToWorkspaceMirror,
    )

    LomoAppUpdateDialog(
        dialogState = activeUpdateDialogState,
        onDismiss = { activeUpdateDialogState = null },
        onStartInAppUpdate = { dialogState ->
            activeUpdateDialogState = null
            features.system.startInAppUpdate(dialogState)
        },
        onOpenReleasePage = uriHandler::openUri,
    )
    SettingsDialogHost(
        uiState = uiState,
        features = features,
        dialogState = dialogState,
        options = resources.dialogOptions,
        migrationPickers = migrationPickers,
        onApplyLanguageTag = ::applyLanguageTag,
    )
}

@Composable
private fun rememberSettingsPageTransition(
    dialogState: SettingsDialogState,
): androidx.compose.animation.core.Transition<SettingsSubPage> {
    val pageTransitionState = remember { SeekableTransitionState(dialogState.activeSubPage) }
    val pageTransition = rememberTransition(pageTransitionState, label = "SettingsSubPagesTransition")
    var isSeekingBack by remember { mutableStateOf(false) }
    LaunchedEffect(dialogState.activeSubPage, isSeekingBack) {
        if (!isSeekingBack) pageTransitionState.animateTo(dialogState.activeSubPage)
    }
    PredictiveBackHandler(enabled = dialogState.activeSubPage != SettingsSubPage.NONE) { events ->
        val initialPage = dialogState.activeSubPage
        val parentPage = if (initialPage == SettingsSubPage.QUICK_BALL) {
            SettingsSubPage.INTERACTION_SECURITY
        } else {
            SettingsSubPage.NONE
        }
        isSeekingBack = true
        try {
            events
                .map { it.progress }
                .predictiveBackProgress(onCancel = { pageTransitionState.animateTo(initialPage) })
                .collect { pageTransitionState.seekTo(it, parentPage) }
            dialogState.activeSubPage = parentPage
            pageTransitionState.animateTo(parentPage)
        } finally {
            isSeekingBack = false
        }
    }
    return pageTransition
}

@Composable
private fun <T> State<SettingsScreenUiState>.section(select: (SettingsScreenUiState) -> T): T =
    remember(this, select) { derivedStateOf(structuralEqualityPolicy()) { select(value) } }.value

@Composable
private fun SettingsSubPagesAnimatedContent(
    uiState: State<SettingsScreenUiState>,
    dialogState: SettingsDialogState,
    features: SettingsFeatures,
    resources: SettingsResources,
    storagePickers: StoragePickerActions,
    migrationPickers: MigrationPickerActions,
    snackbarHostState: SnackbarHostState,
    currentVersion: String,
    isDebuggable: Boolean,
    manualUpdateState: SettingsManualUpdateState,
    onBackClick: () -> Unit,
    onOpenAvailableUpdateDialog: (AppUpdateInfo) -> Unit,
    onOpenSyncCenter: (() -> Unit)? = null,
    onOpenWorkspaceMirror: (() -> Unit)? = null,
) {
    val pageTransition = rememberSettingsPageTransition(dialogState)
    val pageStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    pageTransition.AnimatedContent(
        transitionSpec = settingsSubPagesTransitionSpec(),
    ) { activePage ->
        pageStates.SaveableStateProvider(activePage.name) {
            when (activePage) {
                SettingsSubPage.NONE -> SettingsScreenScaffold(
                    onBackClick = onBackClick,
                    snackbarHostState = snackbarHostState,
                    uiState = uiState.section { it.home() },
                    dialogState = dialogState,
                    features = features,
                    resources = resources,
                    storagePickers = storagePickers,
                    currentVersion = currentVersion,
                    manualUpdateState = manualUpdateState,
                    onOpenAvailableUpdateDialog = onOpenAvailableUpdateDialog,
                )

                SettingsSubPage.SYNC_BACKUP -> SyncBackupSettingsPage(
                    uiState = uiState.section {
                        SyncBackupPageState(it.storage, it.lanShare, it.snapshot, it.git, it.webDav, it.s3)
                    },
                    dialogState = dialogState,
                    features = features,
                    dialogOptions = resources.dialogOptions,
                    storagePickers = storagePickers,
                    migrationPickers = migrationPickers,
                    snackbarHostState = snackbarHostState,
                    onBack = { dialogState.activeSubPage = SettingsSubPage.NONE },
                    onOpenSyncCenter = onOpenSyncCenter,
                    onOpenWorkspaceMirror = onOpenWorkspaceMirror,
                )

                SettingsSubPage.STORAGE_FORMATS -> StorageFormatsSettingsPage(
                    uiState = uiState.section {
                        StorageFormatsPageState(
                            it.storage.filenameFormat,
                            it.storage.timestampFormat,
                            it.display.calendarHeatmapThresholds,
                            it.shareCard,
                        )
                    },
                    dialogState = dialogState,
                    features = features,
                    onBack = { dialogState.activeSubPage = SettingsSubPage.NONE },
                )

                SettingsSubPage.INTERACTION_SECURITY -> InteractionSecuritySettingsPage(
                    uiState = uiState.section { it.interaction },
                    features = features,
                    onOpenQuickBall = { dialogState.activeSubPage = SettingsSubPage.QUICK_BALL },
                    onBack = { dialogState.activeSubPage = SettingsSubPage.NONE },
                )

                SettingsSubPage.QUICK_BALL -> QuickBallSettingsPage(
                    config = uiState.section { it.interaction.quickBallConfig },
                    feature = features.interaction,
                    onBack = { dialogState.activeSubPage = SettingsSubPage.INTERACTION_SECURITY },
                )

                SettingsSubPage.TYPOGRAPHY -> TypographySettingsPage(
                    uiState = uiState.section { it.display },
                    displayFeature = features.display,
                    onBack = { dialogState.activeSubPage = SettingsSubPage.NONE },
                )

                SettingsSubPage.COLOR_PALETTE -> ColorPaletteSettingsPage(
                    uiState = uiState.section { it.display },
                    displayFeature = features.display,
                    onBack = { dialogState.activeSubPage = SettingsSubPage.NONE },
                )

                SettingsSubPage.FONT -> FontSettingsPage(
                    uiState = uiState.section { it.display },
                    displayFeature = features.display,
                    onBack = { dialogState.activeSubPage = SettingsSubPage.NONE },
                )

                SettingsSubPage.ABOUT -> AboutSettingsPage(
                    system = uiState.section { it.system },
                    filenameFormat = uiState.section { it.storage.filenameFormat },
                    timestampFormat = uiState.section { it.storage.timestampFormat },
                    aboutState =
                    AboutSectionState(
                        currentVersion = currentVersion,
                        manualUpdateState = manualUpdateState,
                        showDebugUpdateTools = isDebuggable,
                    ),
                    features = features,
                    onOpenAvailableUpdateDialog = onOpenAvailableUpdateDialog,
                    onPreviewDebugUpdate = features.system::openDebugLatestReleasePreview,
                    onBack = { dialogState.activeSubPage = SettingsSubPage.NONE },
                )
            }
        }
    }
}

@Composable
private fun settingsSubPagesTransitionSpec(): AnimatedContentTransitionScope<SettingsSubPage>.() -> ContentTransform {
    val scheme = com.lomo.ui.theme.LocalLomoMotion.current.layout
    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val pageOffsetPx = with(density) { com.lomo.ui.theme.PageTransitionDistance.toPx() }
    val forward = if (layoutDirection == LayoutDirection.Ltr) 1 else -1
    return {
        val direction = if (initialState == SettingsSubPage.NONE) forward else -forward
        com.lomo.ui.theme.pageEnterTransition(scheme, direction, pageOffsetPx) togetherWith
            com.lomo.ui.theme.pageExitTransition(scheme, -direction, pageOffsetPx)
    }
}

@Composable
private fun HandleSettingsUpdateDialogs(
    manualUpdateState: SettingsManualUpdateState,
    debugPreviewDialogState: AppUpdateInfo?,
    lastShownUpdateDialogKey: String?,
    onLastShownUpdateDialogKeyChange: (String) -> Unit,
    onActiveUpdateDialogStateChange: (AppUpdateInfo?) -> Unit,
    onConsumeDebugPreviewDialog: () -> Unit,
) {
    LaunchedEffect(manualUpdateState) {
        val updateState = manualUpdateState as? SettingsManualUpdateState.UpdateAvailable ?: return@LaunchedEffect
        val dialogKey = "${updateState.dialogState.url}#${updateState.dialogState.version}"
        if (dialogKey != lastShownUpdateDialogKey) {
            onLastShownUpdateDialogKeyChange(dialogKey)
            onActiveUpdateDialogStateChange(updateState.dialogState)
        }
    }
    LaunchedEffect(debugPreviewDialogState) {
        val previewDialog = debugPreviewDialogState ?: return@LaunchedEffect
        onActiveUpdateDialogStateChange(previewDialog)
        onConsumeDebugPreviewDialog()
    }
}

@Composable
private fun settingsResources(): SettingsResources {
    val locales = AppCompatDelegate.getApplicationLocales()
    val currentLanguageTag = if (!locales.isEmpty) {
        locales[0]?.toLanguageTag() ?: SYSTEM_LANGUAGE_TAG
    } else {
        SYSTEM_LANGUAGE_TAG
    }
    val dialogOptions = settingsDialogOptions(currentLanguageTag)
    val unknownErrorMessage = stringResource(R.string.error_unknown)
    val gitConflictSummary = stringResource(R.string.settings_git_sync_conflict_summary)
    val gitDirectPathRequired = stringResource(R.string.settings_git_sync_direct_path_required)
    return remember(currentLanguageTag, dialogOptions, unknownErrorMessage, gitConflictSummary, gitDirectPathRequired) {
        SettingsResources(
            currentLanguageTag = currentLanguageTag,
            dialogOptions = dialogOptions,
            messages = SettingsMessages(
                unknownErrorMessage = unknownErrorMessage,
                gitConflictSummary = gitConflictSummary,
                gitDirectPathRequired = gitDirectPathRequired,
            ),
        )
    }
}

@Composable
private fun settingsDialogOptions(currentLanguageTag: String): SettingsDialogOptions {
    val themeModeLabels =
        mapOf(
            ThemeMode.SYSTEM to stringResource(R.string.settings_system),
            ThemeMode.LIGHT to stringResource(R.string.settings_light_mode),
            ThemeMode.DARK to stringResource(R.string.settings_dark_mode),
        )
    val languageLabels =
        mapOf(
            SYSTEM_LANGUAGE_TAG to stringResource(R.string.settings_system),
            ENGLISH_LANGUAGE_TAG to stringResource(R.string.settings_english),
            SIMPLIFIED_CHINESE_LANGUAGE_TAG to stringResource(R.string.settings_simplified_chinese),
            HANS_CHINESE_LANGUAGE_TAG to stringResource(R.string.settings_simplified_chinese),
        )
    val gitSyncIntervalLabels =
        mapOf(
            "30min" to stringResource(R.string.settings_git_sync_interval_30min),
            "1h" to stringResource(R.string.settings_git_sync_interval_1h),
            "6h" to stringResource(R.string.settings_git_sync_interval_6h),
            "12h" to stringResource(R.string.settings_git_sync_interval_12h),
            "24h" to stringResource(R.string.settings_git_sync_interval_24h),
        )
    val webDavProviderLabels =
        mapOf(
            WebDavProvider.NUTSTORE to stringResource(R.string.settings_webdav_provider_nutstore),
            WebDavProvider.NEXTCLOUD to stringResource(R.string.settings_webdav_provider_nextcloud),
            WebDavProvider.CUSTOM to stringResource(R.string.settings_webdav_provider_custom),
        )
    val s3PathStyleLabels =
        mapOf(
            S3PathStyle.AUTO to stringResource(R.string.settings_s3_path_style_auto),
            S3PathStyle.PATH_STYLE to stringResource(R.string.settings_s3_path_style_path_style),
            S3PathStyle.VIRTUAL_HOSTED to stringResource(R.string.settings_s3_path_style_virtual_hosted),
        )
    val s3EncryptionModeLabels =
        mapOf(
            S3EncryptionMode.NONE to stringResource(R.string.settings_s3_encryption_mode_none),
            S3EncryptionMode.RCLONE_CRYPT to stringResource(R.string.settings_s3_encryption_mode_rclone_crypt),
        )
    val s3RcloneFilenameEncryptionLabels =
        mapOf(
            S3RcloneFilenameEncryption.STANDARD to
                stringResource(R.string.settings_s3_rclone_filename_encryption_standard),
            S3RcloneFilenameEncryption.OBFUSCATE to
                stringResource(R.string.settings_s3_rclone_filename_encryption_obfuscate),
            S3RcloneFilenameEncryption.OFF to
                stringResource(R.string.settings_s3_rclone_filename_encryption_off),
        )
    val s3RcloneFilenameEncodingLabels =
        mapOf(
            S3RcloneFilenameEncoding.BASE64 to stringResource(R.string.settings_s3_rclone_filename_encoding_base64),
            S3RcloneFilenameEncoding.BASE32 to stringResource(R.string.settings_s3_rclone_filename_encoding_base32),
            S3RcloneFilenameEncoding.BASE32768 to
                stringResource(R.string.settings_s3_rclone_filename_encoding_base32768),
        )
    return remember(
        currentLanguageTag,
        languageLabels,
        themeModeLabels,
        gitSyncIntervalLabels,
        webDavProviderLabels,
        s3PathStyleLabels,
        s3EncryptionModeLabels,
        s3RcloneFilenameEncryptionLabels,
        s3RcloneFilenameEncodingLabels,
    ) {
        SettingsDialogOptions(
            themeModes = ThemeMode.entries,
            filenameFormats = StorageFilenameFormats.supportedPatterns,
            timestampFormats = StorageTimestampFormats.supportedPatterns,
            gitSyncIntervals = GitSyncIntervalOptions,
            snapshotRetentionCounts = SnapshotPreferenceOptions.RETENTION_COUNT_OPTIONS,
            snapshotRetentionDays = SnapshotPreferenceOptions.RETENTION_DAY_OPTIONS,
            webDavProviders = WebDavProvider.entries,
            s3PathStyles = S3PathStyle.entries,
            s3EncryptionModes = S3EncryptionMode.entries,
            s3RcloneFilenameEncryptions = S3RcloneFilenameEncryption.entries,
            s3RcloneFilenameEncodings = S3RcloneFilenameEncoding.entries,
            languageTag = currentLanguageTag,
            languageLabels = languageLabels,
            themeModeLabels = themeModeLabels,
            gitSyncIntervalLabels = gitSyncIntervalLabels,
            webDavProviderLabels = webDavProviderLabels,
            s3PathStyleLabels = s3PathStyleLabels,
            s3EncryptionModeLabels = s3EncryptionModeLabels,
            s3RcloneFilenameEncryptionLabels = s3RcloneFilenameEncryptionLabels,
            s3RcloneFilenameEncodingLabels = s3RcloneFilenameEncodingLabels,
        )
    }
}

private fun applyLanguageTag(tag: String) {
    val locales =
        if (tag == SYSTEM_LANGUAGE_TAG) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(tag)
        }
    AppCompatDelegate.setApplicationLocales(locales)
}
