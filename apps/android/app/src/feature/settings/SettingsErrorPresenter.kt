package com.lomo.app.feature.settings

import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.lomo.app.R
import com.lomo.domain.model.GitSyncErrorCode
import com.lomo.domain.model.S3SyncErrorCode
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.WebDavSyncErrorCode
import java.util.Locale

object SettingsErrorPresenter {
    @Composable
    fun syncErrorMessage(provider: SyncBackendType, code: String?, detail: String?): String {
        val resources = LocalResources.current
        fun text(id: Int) = resources.getString(id)
        fun message(fallback: Int = R.string.error_unknown): String = actionableSyncDetail(detail) ?: text(fallback)

        return when (provider) {
            SyncBackendType.GIT -> when (enumValueOrDefault(code, GitSyncErrorCode.UNKNOWN)) {
                GitSyncErrorCode.NOT_CONFIGURED -> text(R.string.settings_git_not_configured_message)

                GitSyncErrorCode.PAT_REQUIRED -> text(R.string.settings_git_pat_required_message)

                GitSyncErrorCode.DIRECT_PATH_REQUIRED -> text(R.string.settings_git_sync_direct_path_required)

                GitSyncErrorCode.REMOTE_URL_NOT_CONFIGURED -> text(R.string.settings_git_repository_url_not_configured)

                GitSyncErrorCode.MEMO_DIRECTORY_NOT_CONFIGURED ->
                    text(R.string.settings_git_memo_directory_not_configured)

                GitSyncErrorCode.NOT_A_GIT_REPOSITORY -> text(R.string.settings_git_repository_not_initialized)

                GitSyncErrorCode.CONFLICT -> text(R.string.settings_git_sync_conflict_summary)

                GitSyncErrorCode.CREDENTIAL_UNREADABLE,
                GitSyncErrorCode.CREDENTIAL_UNAUTHORIZED,
                GitSyncErrorCode.UNKNOWN,
                -> message()
            }

            SyncBackendType.WEBDAV -> when (enumValueOrDefault(code, WebDavSyncErrorCode.UNKNOWN)) {
                WebDavSyncErrorCode.NOT_CONFIGURED -> text(R.string.settings_webdav_not_configured_message)
                WebDavSyncErrorCode.CONNECTION_FAILED, WebDavSyncErrorCode.UNKNOWN -> message()
            }

            SyncBackendType.S3 -> when (enumValueOrDefault(code, S3SyncErrorCode.UNKNOWN)) {
                S3SyncErrorCode.NOT_CONFIGURED -> text(R.string.settings_s3_not_configured_message)
                S3SyncErrorCode.AUTH_FAILED -> message(R.string.settings_s3_auth_failed_message)
                S3SyncErrorCode.BUCKET_ACCESS_FAILED -> message(R.string.settings_s3_bucket_access_failed_message)
                S3SyncErrorCode.REMOTE_LAYOUT_VIOLATION -> text(R.string.settings_s3_remote_layout_violation_message)
                S3SyncErrorCode.ENCRYPTION_FAILED -> message(R.string.settings_s3_encryption_failed_message)
                S3SyncErrorCode.CONNECTION_FAILED, S3SyncErrorCode.UNKNOWN -> message()
            }

            SyncBackendType.INBOX, SyncBackendType.NONE, SyncBackendType.UNKNOWN ->
                detail ?: text(R.string.error_unknown)
        }
    }

    @Composable
    internal fun relativeSyncSubtitle(lastSyncTime: Long, syncedResId: Int, neverResId: Int): String {
        if (lastSyncTime <= 0) return stringResource(neverResId)
        val relative =
            DateUtils
                .getRelativeTimeSpanString(
                    lastSyncTime,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS,
                ).toString()
        return stringResource(syncedResId, relative)
    }
}

internal fun actionableSyncDetail(detail: String?): String? = detail?.run {
    lineSequence().map(String::trim).firstOrNull { line ->
        line.isNotBlank() && !bareException.matches(line) && !line.isGenericFailureWrapper()
    }
}

private val bareException = Regex("""[\w.$]+(?:Exception|Error):?""")

private fun String.isGenericFailureWrapper(): Boolean {
    val normalized = lowercase(Locale.ROOT)
    return normalized.contains("s3 sync failed") ||
        normalized.contains("s3 connection failed") ||
        normalized.contains("webdav sync failed") ||
        normalized.contains("git sync failed")
}
