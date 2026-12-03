package com.lomo.app.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.lomo.app.R
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.GitMediaConflictChoice
import com.lomo.domain.model.GitMediaConflictPage
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.GitMediaSyncStatus
import com.lomo.domain.usecase.GitMediaSyncUseCase
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.settings.PreferenceItem
import com.lomo.ui.icon.LomoIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class SettingsGitMediaSyncViewModel(private val config: GitMediaSyncUseCase) : ViewModel() {
    private val interactions = MutableStateFlow(GitMediaSyncInteraction())
    val uiState: StateFlow<GitMediaSyncUiState> = combine(
        config.provider,
        config.status,
        interactions,
    ) { provider, status, interaction ->
        GitMediaSyncUiState(provider, status, interaction)
    }.stateIn(viewModelScope, appWhileSubscribed(), GitMediaSyncUiState(status = config.status.value))

    fun select(provider: GitMediaSyncProvider) {
        viewModelScope.launch {
            try {
                config.selectProvider(provider)
                interactions.update { it.copy(error = null) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                interactions.update { it.copy(error = error.message ?: error.javaClass.simpleName) }
            }
        }
    }

    fun loadConflicts(cursor: UInt = 0u) = runConflictAction { config.conflicts(cursor) }

    fun chooseConflict(page: GitMediaConflictPage, path: String, choice: GitMediaConflictChoice) = runConflictAction {
        config.resolve(page, path, choice)
        config.conflicts(0u)
    }

    private fun runConflictAction(action: suspend () -> GitMediaConflictPage) {
        if (interactions.value.conflicts == MediaConflictDialogState.Loading) return
        interactions.update { it.copy(conflicts = MediaConflictDialogState.Loading) }
        viewModelScope.launch {
            val result = try {
                MediaConflictDialogState.Ready(action())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                MediaConflictDialogState.Failed(error.message ?: error.javaClass.simpleName)
            }
            interactions.update { it.copy(conflicts = result) }
        }
    }
}

internal data class GitMediaSyncUiState(
    val provider: GitMediaSyncProvider = GitMediaSyncProvider.Disabled,
    val status: GitMediaSyncStatus,
    val interaction: GitMediaSyncInteraction = GitMediaSyncInteraction(),
)

internal data class GitMediaSyncInteraction(
    val error: String? = null,
    val conflicts: MediaConflictDialogState = MediaConflictDialogState.Idle,
)

internal sealed interface MediaConflictDialogState {
    data object Idle : MediaConflictDialogState
    data object Loading : MediaConflictDialogState
    data class Ready(val page: GitMediaConflictPage) : MediaConflictDialogState
    data class Failed(val error: String) : MediaConflictDialogState
}

@Composable
internal fun GitMediaSyncPreference(viewModel: SettingsGitMediaSyncViewModel = injectedKoinViewModel()) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val (provider, status, interaction) = uiState
    var showProviders by rememberSaveable { mutableStateOf(false) }
    var showConflicts by rememberSaveable { mutableStateOf(false) }
    val providerLabel = stringResource(provider.labelRes())
    PreferenceItem(
        title = stringResource(R.string.git_media_sync_title),
        subtitle = interaction.error ?: when (val current = status) {
            GitMediaSyncStatus.Idle -> providerLabel
            GitMediaSyncStatus.Running -> stringResource(R.string.git_media_sync_running, providerLabel)
            GitMediaSyncStatus.Completed -> stringResource(R.string.git_media_sync_completed, providerLabel)
            is GitMediaSyncStatus.Conflicts -> stringResource(R.string.git_media_sync_conflicts, current.count)
            GitMediaSyncStatus.NeedsConfiguration -> stringResource(R.string.git_media_sync_needs_config, providerLabel)
            is GitMediaSyncStatus.Failed -> stringResource(R.string.git_media_sync_failed, current.diagnostic)
        },
        icon = LomoIcons.ContentCopy,
        enabled = status != GitMediaSyncStatus.Running,
        onClick = { showProviders = true },
    )
    if (provider.usesObjectStorage) {
        PreferenceItem(
            title = stringResource(R.string.git_media_conflict_title),
            enabled = status != GitMediaSyncStatus.Running,
            onClick = {
                viewModel.loadConflicts()
                showConflicts = true
            },
        )
    }
    if (showConflicts) {
        AlertDialog(
            onDismissRequest = { showConflicts = false },
            title = { Text(stringResource(R.string.git_media_conflict_title)) },
            text = {
                MediaConflictList(interaction.conflicts, viewModel::loadConflicts, viewModel::chooseConflict)
            },
            confirmButton = {
                LomoTextButton(onClick = { showConflicts = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    if (showProviders) {
        AlertDialog(
            onDismissRequest = { showProviders = false },
            title = { Text(stringResource(R.string.git_media_sync_title)) },
            text = { Text(stringResource(R.string.git_media_sync_explanation)) },
            confirmButton = {
                GitMediaSyncProvider.entries.forEach { candidate ->
                    LomoTextButton(onClick = {
                        viewModel.select(candidate)
                        showProviders = false
                    }) {
                        Text(stringResource(candidate.labelRes()))
                    }
                }
            },
        )
    }
}

@Composable
private fun MediaConflictList(
    state: MediaConflictDialogState,
    onLoadMore: (UInt) -> Unit,
    onChoose: (GitMediaConflictPage, String, GitMediaConflictChoice) -> Unit,
) {
    when (state) {
        MediaConflictDialogState.Idle, MediaConflictDialogState.Loading -> Text(
            stringResource(R.string.git_media_conflict_loading),
        )

        is MediaConflictDialogState.Failed -> Text(state.error)

        is MediaConflictDialogState.Ready -> {
            val page = state.page
            Column {
                if (page.paths.isEmpty()) Text(stringResource(R.string.git_media_conflict_empty))
                if (page.paths.isNotEmpty()) Text(stringResource(R.string.git_media_conflict_apply))
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(page.paths, key = { it }) { path ->
                        Text(path)
                        Row {
                            LomoTextButton(onClick = {
                                onChoose(page, path, GitMediaConflictChoice.KeepLocal)
                            }) { Text(stringResource(R.string.git_media_conflict_keep_local)) }
                            LomoTextButton(onClick = {
                                onChoose(page, path, GitMediaConflictChoice.KeepRemote)
                            }) { Text(stringResource(R.string.git_media_conflict_keep_remote)) }
                        }
                    }
                    page.nextCursor?.let { next ->
                        item {
                            LomoTextButton(onClick = { onLoadMore(next) }) {
                                Text(stringResource(R.string.git_media_conflict_next))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun GitMediaSyncProvider.labelRes(): Int = when (this) {
    GitMediaSyncProvider.Disabled -> R.string.git_media_sync_disabled
    GitMediaSyncProvider.GitSmallMedia -> R.string.git_media_sync_small_git
    GitMediaSyncProvider.WebDav -> R.string.git_media_sync_webdav
    GitMediaSyncProvider.S3 -> R.string.git_media_sync_s3
}
