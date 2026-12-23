package com.lomo.app.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.lomo.app.R
import com.lomo.domain.model.SyncBackendType

@Composable
internal fun connectionTestSubtitle(provider: SyncBackendType, state: RemoteProviderConnectionTestState): String =
    when (state) {
        RemoteProviderConnectionTestState.Idle -> ""

        RemoteProviderConnectionTestState.Testing -> stringResource(provider.connectionTestingResId())

        is RemoteProviderConnectionTestState.Success -> stringResource(provider.connectionSuccessResId())

        is RemoteProviderConnectionTestState.Error ->
            stringResource(
                state.provider.connectionFailedResId(),
                SettingsErrorPresenter.syncErrorMessage(state.provider, state.providerCode, state.detail),
            )
    }

private fun SyncBackendType.connectionTestingResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_test_connection_testing
    SyncBackendType.WEBDAV -> R.string.settings_webdav_test_connection_testing
    else -> R.string.settings_s3_test_connection_testing
}

private fun SyncBackendType.connectionSuccessResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_test_connection_success
    SyncBackendType.WEBDAV -> R.string.settings_webdav_test_connection_success
    else -> R.string.settings_s3_test_connection_success
}

private fun SyncBackendType.connectionFailedResId(): Int = when (this) {
    SyncBackendType.GIT -> R.string.settings_git_test_connection_failed
    SyncBackendType.WEBDAV -> R.string.settings_webdav_test_connection_failed
    else -> R.string.settings_s3_test_connection_failed
}
