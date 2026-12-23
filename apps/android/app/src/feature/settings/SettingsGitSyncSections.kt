package com.lomo.app.feature.settings

import androidx.compose.ui.res.stringResource
import com.lomo.app.R
import com.lomo.domain.model.CredentialField
import com.lomo.ui.component.settings.PreferenceItem
import com.lomo.ui.component.settings.SettingsGroupScope
import com.lomo.ui.icon.LomoIcons

internal fun SettingsGroupScope.gitSyncSettingsSection(
    state: GitSectionState,
    gitMediaSyncState: GitMediaSyncUiState,
    labels: RemoteProviderSectionLabels,
    dialogs: GitSyncDialogActions,
    actions: RemoteProviderSectionActions,
    onOpenGitMediaSyncProviderPicker: () -> Unit,
    onOpenGitMediaSyncConflicts: () -> Unit,
) {
    remoteProviderSection(
        providerSettings = state.providerSettings,
        labels = labels,
        actions = actions,
        providerSettingsContent = {
            gitSyncConnectionPreferences(
                state = state,
                onOpenRemoteUrlDialog = dialogs.openRemoteUrl,
                onOpenBranchDialog = dialogs.openBranch,
                onOpenPatDialog = dialogs.openPat,
            )
            gitSyncAuthorPreferences(
                state = state,
                onOpenAuthorNameDialog = dialogs.openAuthorName,
                onOpenAuthorEmailDialog = dialogs.openAuthorEmail,
            )
            gitMediaSyncPreferences(
                uiState = gitMediaSyncState,
                onOpenProviderPicker = onOpenGitMediaSyncProviderPicker,
                onOpenConflicts = onOpenGitMediaSyncConflicts,
            )
        },
        providerActionContent = {
            item {
                PreferenceItem(
                    title = stringResource(R.string.settings_git_reset_repo),
                    subtitle = stringResource(R.string.settings_git_reset_repo_subtitle),
                    icon = LomoIcons.DeleteForever,
                    onClick = dialogs.openReset,
                )
            }
        },
    )
}

private fun SettingsGroupScope.gitSyncConnectionPreferences(
    state: GitSectionState,
    onOpenRemoteUrlDialog: () -> Unit,
    onOpenBranchDialog: () -> Unit,
    onOpenPatDialog: () -> Unit,
) {
    val providerSettings = state.providerSettings
    item {
        PreferenceItem(
            title = stringResource(R.string.settings_git_remote_url),
            subtitle = state.remoteUrl.ifBlank { stringResource(R.string.settings_not_set) },
            icon = LomoIcons.Link,
            onClick = onOpenRemoteUrlDialog,
        )
    }
    item {
        PreferenceItem(
            title = stringResource(R.string.settings_git_branch),
            subtitle = state.branch.ifBlank { stringResource(R.string.settings_not_set) },
            icon = LomoIcons.AccountTree,
            onClick = onOpenBranchDialog,
        )
    }
    item {
        PreferenceItem(
            title = stringResource(R.string.settings_git_pat),
            subtitle =
            credentialStatusSubtitle(
                status = providerSettings.credentials.statusFor(CredentialField.GIT_TOKEN),
                configuredResId = R.string.settings_git_pat_configured,
                missingResId = R.string.settings_git_pat_not_set,
            ),
            icon = LomoIcons.Lock,
            onClick = onOpenPatDialog,
        )
    }
}

private fun SettingsGroupScope.gitSyncAuthorPreferences(
    state: GitSectionState,
    onOpenAuthorNameDialog: () -> Unit,
    onOpenAuthorEmailDialog: () -> Unit,
) {
    item {
        PreferenceItem(
            title = stringResource(R.string.settings_git_author_name),
            subtitle = state.authorName.ifBlank { stringResource(R.string.settings_not_set) },
            icon = LomoIcons.Person,
            onClick = onOpenAuthorNameDialog,
        )
    }
    item {
        PreferenceItem(
            title = stringResource(R.string.settings_git_author_email),
            subtitle = state.authorEmail.ifBlank { stringResource(R.string.settings_not_set) },
            icon = LomoIcons.Email,
            onClick = onOpenAuthorEmailDialog,
        )
    }
}
