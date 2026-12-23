package com.lomo.app.feature.settings

import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.S3EncryptionMode
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.S3RcloneFilenameEncoding
import com.lomo.domain.model.S3RcloneFilenameEncryption
import com.lomo.domain.model.StorageArea
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** A section uses the same projection for the first frame and subsequent updates. */
internal class SettingsStateProvider(
    config: SettingsPreferences,
    lan: SettingsLanShareCoordinator,
    git: SettingsGitCoordinator,
    dav: SettingsWebDavCoordinator,
    s3: SettingsS3Coordinator,
    errors: StateFlow<SettingsOperationError?>,
    private val scope: CoroutineScope,
) {
    private val repository = config.repository

    private fun directory(area: StorageArea): StateFlow<DirectoryDisplayState> =
        repository.observeDisplayName(area).map(DirectoryDisplayState::Resolved)
            .settingsStateIn(scope, DirectoryDisplayState.Loading)

    private data class Appearance(
        val display: DisplaySectionState,
        val interaction: InteractionSectionState,
        val share: ShareCardSectionState,
    )

    private val appearance = section(
        config.current.appPreferences,
        config.fonts.observeFonts().settingsStateIn(scope, emptyList()),
        repository.getColorHistory().settingsStateIn(scope, emptyList()),
        repository.isAppLockEnabled().settingsStateIn(scope, PreferenceDefaults.APP_LOCK_ENABLED),
    ) { app, fonts, history, locked ->
        Appearance(
            DisplaySectionState(
                themeMode = app.themeMode,
                pureBlackDark = app.pureBlackDark,
                calendarHeatmapThresholds = app.calendarHeatmapThresholds,
                colorSource = app.colorSource,
                contrastLevel = app.contrastLevel,
                fontPreference = app.fontPreference,
                availableCustomFonts = fonts.toImmutableList(),
                colorHistory = history.toImmutableList(),
                typographyFontSizeScale = app.typographyFontSizeScale,
                typographyLineHeightScale = app.typographyLineHeightScale,
                typographyLetterSpacingScale = app.typographyLetterSpacingScale,
                typographyParagraphSpacingScale = app.typographyParagraphSpacingScale,
            ),
            InteractionSectionState(
                hapticEnabled = app.hapticFeedbackEnabled,
                showInputHints = app.showInputHints,
                doubleTapEditEnabled = app.doubleTapEditEnabled,
                freeTextCopyEnabled = app.freeTextCopyEnabled,
                autoOpenInputOnForeground = app.autoOpenInputOnForeground,
                appLockEnabled = locked,
                quickSaveOnBackEnabled = app.quickSaveOnBackEnabled,
                scrollbarEnabled = app.scrollbarEnabled,
                quickBallConfig = app.quickBallConfig,
            ),
            ShareCardSectionState(app.shareCardShowTime, app.shareCardShowBrand, app.shareCardSignatureText),
        )
    }

    private data class Local(
        val storage: StorageSectionState,
        val snapshot: SnapshotSectionState,
        val sharing: LanShareSectionState,
        val system: SystemSectionState,
    )

    private val directories = section(
        directory(StorageArea.ROOT),
        directory(StorageArea.IMAGE),
        directory(StorageArea.VOICE),
        ::Triple,
    )
    private val storage = section(
        directories,
        repository.isSyncInboxEnabled().settingsStateIn(scope, PreferenceDefaults.SYNC_INBOX_ENABLED),
        directory(StorageArea.SYNC_INBOX),
        repository.getStorageFilenameFormat().settingsStateIn(scope, PreferenceDefaults.STORAGE_FILENAME_FORMAT),
        repository.getStorageTimestampFormat().settingsStateIn(scope, PreferenceDefaults.STORAGE_TIMESTAMP_FORMAT),
    ) { (root, images, voice), enabled, inbox, filename, timestamp ->
        StorageSectionState(root, images, voice, enabled, inbox, filename, timestamp)
    }
    private val history = section(
        config.snapshots.isMemoSnapshotsEnabled().settingsStateIn(scope, PreferenceDefaults.MEMO_SNAPSHOTS_ENABLED),
        config.snapshots.getMemoSnapshotMaxCount().settingsStateIn(scope, PreferenceDefaults.MEMO_SNAPSHOT_MAX_COUNT),
        config.snapshots.getMemoSnapshotMaxAgeDays().settingsStateIn(
            scope,
            PreferenceDefaults.MEMO_SNAPSHOT_MAX_AGE_DAYS,
        ),
        ::SnapshotSectionState,
    )
    private val local = section(
        storage,
        history,
        lan.lanShareEnabled,
        lan.lanShareDeviceName,
        repository.isCheckUpdatesOnStartupEnabled().settingsStateIn(scope, PreferenceDefaults.CHECK_UPDATES_ON_STARTUP),
    ) { folders, snapshots, enabled, device, updates ->
        Local(folders, snapshots, LanShareSectionState(enabled, device), SystemSectionState(updates))
    }

    private data class GitIdentity(val url: String, val branch: String, val author: String, val email: String)

    private val gitIdentity = section(
        git.gitRemoteUrl,
        git.gitBranch,
        git.gitAuthorName,
        git.gitAuthorEmail,
        ::GitIdentity,
    )
    private val gitState = section(git.provider.model, gitIdentity, git.resetInProgress) { provider, identity, reset ->
        GitSectionState(provider, identity.url, identity.branch, identity.author, identity.email, reset)
    }
    private val davState = section(
        dav.provider.model,
        dav.webDavProvider,
        dav.webDavBaseUrl,
        dav.webDavEndpointUrl,
        dav.webDavUsername,
        ::WebDavSectionState,
    )

    private data class S3Location(
        val endpoint: String,
        val region: String,
        val bucket: String,
        val prefix: String,
        val directory: String,
    )

    private data class S3Routing(
        val style: S3PathStyle,
        val mode: S3EncryptionMode,
        val names: S3RcloneFilenameEncryption,
        val encoding: S3RcloneFilenameEncoding,
    )

    private data class S3Options(val directories: Boolean, val data: Boolean, val suffix: String)

    private val location = section(
        s3.s3EndpointUrl,
        s3.s3Region,
        s3.s3Bucket,
        s3.s3Prefix,
        s3.s3LocalSyncDirectory,
        ::S3Location,
    )
    private val routing = section(
        s3.s3PathStyle,
        s3.s3EncryptionMode,
        s3.s3RcloneFilenameEncryption,
        s3.s3RcloneFilenameEncoding,
        ::S3Routing,
    )
    private val options = section(
        s3.s3RcloneDirectoryNameEncryption,
        s3.s3RcloneDataEncryptionEnabled,
        s3.s3RcloneEncryptedSuffix,
        ::S3Options,
    )
    private val s3State = section(
        s3.provider.model,
        location,
        routing,
        options,
    ) { provider, target, route, encryption ->
        S3SectionState(
            providerSettings = provider,
            endpointUrl = target.endpoint,
            region = target.region,
            bucket = target.bucket,
            prefix = target.prefix,
            localSyncDirectory = target.directory,
            pathStyle = route.style,
            encryptionMode = route.mode,
            rcloneFilenameEncryption = route.names,
            rcloneFilenameEncoding = route.encoding,
            rcloneDirectoryNameEncryption = encryption.directories,
            rcloneDataEncryptionEnabled = encryption.data,
            rcloneEncryptedSuffix = encryption.suffix,
        )
    }

    private data class Remotes(val git: GitSectionState, val dav: WebDavSectionState, val s3: S3SectionState)

    private val remotes = section(gitState, davState, s3State, ::Remotes)

    val initial = screen(appearance.value, local.value, remotes.value, errors.value)
    val changes = combine(appearance, local, remotes, errors) { app, local, remotes, error ->
        screen(app, local, remotes, error)
    }

    private fun screen(app: Appearance, local: Local, remotes: Remotes, error: SettingsOperationError?) =
        SettingsScreenUiState(
            storage = local.storage,
            display = app.display,
            lanShare = local.sharing,
            shareCard = app.share,
            snapshot = local.snapshot,
            git = remotes.git,
            webDav = remotes.dav,
            s3 = remotes.s3,
            interaction = app.interaction,
            system = local.system,
            operationError = error,
        )

    private fun <A, B, C, T> section(a: StateFlow<A>, b: StateFlow<B>, c: StateFlow<C>, build: (A, B, C) -> T) =
        combine(a, b, c) { x, y, z -> build(x, y, z) }
            .settingsStateIn(scope, build(a.value, b.value, c.value))

    private fun <A, B, C, D, T> section(
        a: StateFlow<A>,
        b: StateFlow<B>,
        c: StateFlow<C>,
        d: StateFlow<D>,
        build: (A, B, C, D) -> T,
    ) = combine(a, b, c, d) { w, x, y, z -> build(w, x, y, z) }
        .settingsStateIn(scope, build(a.value, b.value, c.value, d.value))

    private fun <A, B, C, D, E, T> section(
        a: StateFlow<A>,
        b: StateFlow<B>,
        c: StateFlow<C>,
        d: StateFlow<D>,
        e: StateFlow<E>,
        build: (A, B, C, D, E) -> T,
    ) = combine(a, b, c, d, e) { v, w, x, y, z -> build(v, w, x, y, z) }
        .settingsStateIn(scope, build(a.value, b.value, c.value, d.value, e.value))
}
