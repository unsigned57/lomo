package com.lomo.app.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.lomo.app.R
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncPhase
import com.lomo.domain.model.UnifiedSyncState

internal fun UnifiedSyncState.canTriggerManualSync(): Boolean = this !is UnifiedSyncState.Running

@Composable
internal fun unifiedSyncNowSubtitle(provider: SyncBackendType, state: UnifiedSyncState, lastSyncTime: Long): String =
    when (state) {
        UnifiedSyncState.Idle, is UnifiedSyncState.Success ->
            SettingsErrorPresenter.relativeSyncSubtitle(
                lastSyncTime = lastSyncTime,
                syncedResId = provider.syncedSubtitleResId(),
                neverResId = provider.neverSubtitleResId(),
            )

        is UnifiedSyncState.Running -> stringResource(state.phase.subtitleResId(provider))

        is UnifiedSyncState.Error ->
            stringResource(
                provider.errorSubtitleResId(),
                SettingsErrorPresenter.syncErrorMessage(provider, state.error.providerCode, state.error.message),
            )

        is UnifiedSyncState.NotConfigured -> stringResource(provider.notConfiguredSubtitleResId())

        is UnifiedSyncState.ConflictDetected -> stringResource(provider.conflictSubtitleResId())

        is UnifiedSyncState.ReviewRequired -> stringResource(R.string.settings_s3_sync_status_initial_preview)
    }

private fun UnifiedSyncPhase.subtitleResId(provider: SyncBackendType): Int = when (this) {
    UnifiedSyncPhase.INITIALIZING ->
        when (provider) {
            SyncBackendType.GIT -> R.string.settings_git_sync_status_initializing
            SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_initializing
            else -> R.string.settings_s3_sync_status_initializing
        }

    UnifiedSyncPhase.CONNECTING ->
        when (provider) {
            SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_connecting
            else -> R.string.settings_s3_sync_status_connecting
        }

    UnifiedSyncPhase.LISTING ->
        when (provider) {
            SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_listing
            else -> R.string.settings_s3_sync_status_listing
        }

    UnifiedSyncPhase.PULLING -> R.string.settings_git_sync_status_pulling

    UnifiedSyncPhase.COMMITTING -> R.string.settings_git_sync_status_committing

    UnifiedSyncPhase.PUSHING -> R.string.settings_git_sync_status_pushing

    UnifiedSyncPhase.UPLOADING ->
        when (provider) {
            SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_uploading
            else -> R.string.settings_s3_sync_status_uploading
        }

    UnifiedSyncPhase.DOWNLOADING ->
        when (provider) {
            SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_downloading
            else -> R.string.settings_s3_sync_status_downloading
        }

    UnifiedSyncPhase.DELETING ->
        when (provider) {
            SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_deleting
            else -> R.string.settings_s3_sync_status_deleting
        }
}

private fun SyncBackendType.syncedSubtitleResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_sync_now_subtitle
    SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_now_subtitle
    else -> R.string.settings_s3_sync_now_subtitle
}

private fun SyncBackendType.neverSubtitleResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_sync_never
    SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_never
    else -> R.string.settings_s3_sync_never
}

private fun SyncBackendType.errorSubtitleResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_sync_status_error
    SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_error
    else -> R.string.settings_s3_sync_status_error
}

private fun SyncBackendType.notConfiguredSubtitleResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_sync_status_not_configured
    SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_not_configured
    else -> R.string.settings_s3_sync_status_not_configured
}

private fun SyncBackendType.conflictSubtitleResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_sync_status_error
    SyncBackendType.WEBDAV -> R.string.settings_webdav_sync_status_error
    else -> R.string.settings_s3_sync_status_conflict
}
