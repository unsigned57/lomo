package com.lomo.app.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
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
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoOutlinedButton
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.dialog.SelectionDialog
import com.lomo.ui.component.settings.PreferenceItem
import com.lomo.ui.component.settings.SettingsGroupScope
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

private val CONFLICT_LIST_MAX_HEIGHT = 360.dp
private val DIALOG_LOADING_INDICATOR_SIZE = 20.dp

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
                interactions.update { it.copy(hasSelectionError = false) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Failed to update Git attachment sync provider")
                interactions.update { it.copy(hasSelectionError = true) }
            }
        }
    }

    fun loadConflicts(cursor: UInt = 0u) = runConflictAction { config.conflicts(cursor) }

    fun chooseConflict(page: MediaConflictDialogState.Ready, path: String, choice: GitMediaConflictChoice) =
        runConflictAction {
            config.resolve(page.toDomainPage(), path, choice)
            config.conflicts(0u)
        }

    private fun runConflictAction(action: suspend () -> GitMediaConflictPage) {
        if (interactions.value.conflicts == MediaConflictDialogState.Loading) return
        interactions.update { it.copy(conflicts = MediaConflictDialogState.Loading) }
        viewModelScope.launch {
            val result = try {
                action().toDialogState()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Failed to read or resolve Git attachment conflicts")
                MediaConflictDialogState.Failed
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
    val hasSelectionError: Boolean = false,
    val conflicts: MediaConflictDialogState = MediaConflictDialogState.Idle,
)

internal sealed interface MediaConflictDialogState {
    data object Idle : MediaConflictDialogState
    data object Loading : MediaConflictDialogState
    data class Ready(
        val provider: GitMediaSyncProvider,
        val sessionId: String,
        val revision: ULong,
        val paths: ImmutableList<String>,
        val nextCursor: UInt?,
    ) : MediaConflictDialogState {
        fun toDomainPage(): GitMediaConflictPage = GitMediaConflictPage(
            provider = provider,
            sessionId = sessionId,
            revision = revision,
            paths = paths,
            nextCursor = nextCursor,
        )
    }

    data object Failed : MediaConflictDialogState
}

private fun GitMediaConflictPage.toDialogState(): MediaConflictDialogState.Ready = MediaConflictDialogState.Ready(
    provider = provider,
    sessionId = sessionId,
    revision = revision,
    paths = paths.toImmutableList(),
    nextCursor = nextCursor,
)

internal fun SettingsGroupScope.gitMediaSyncPreferences(
    uiState: GitMediaSyncUiState,
    onOpenProviderPicker: () -> Unit,
    onOpenConflicts: () -> Unit,
) {
    val provider = uiState.provider
    val status = uiState.status
    val running = status == GitMediaSyncStatus.Running
    item {
        val providerLabel = stringResource(provider.labelRes())
        PreferenceItem(
            title = stringResource(R.string.git_media_sync_title),
            subtitle =
            if (uiState.interaction.hasSelectionError) {
                stringResource(R.string.git_media_sync_update_failed)
            } else {
                when (val current = status) {
                    GitMediaSyncStatus.Idle -> providerLabel

                    GitMediaSyncStatus.Running -> stringResource(R.string.git_media_sync_running, providerLabel)

                    GitMediaSyncStatus.Completed -> stringResource(R.string.git_media_sync_completed, providerLabel)

                    is GitMediaSyncStatus.Conflicts -> pluralStringResource(
                        R.plurals.git_media_sync_conflicts,
                        current.count,
                        current.count,
                    )

                    GitMediaSyncStatus.NeedsConfiguration -> stringResource(
                        R.string.git_media_sync_needs_config,
                        providerLabel,
                    )

                    is GitMediaSyncStatus.Failed -> stringResource(R.string.git_media_sync_failed_generic)
                }
            },
            icon = LomoIcons.PhotoLibrary,
            enabled = !running,
            onClick = onOpenProviderPicker,
        )
    }
    expandable(visible = provider.usesObjectStorage, label = "git-media-conflicts") {
        item {
            val conflictSubtitle =
                when (val current = status) {
                    is GitMediaSyncStatus.Conflicts -> pluralStringResource(
                        R.plurals.git_media_sync_conflicts,
                        current.count,
                        current.count,
                    )

                    else -> stringResource(R.string.git_media_conflict_subtitle)
                }
            PreferenceItem(
                title = stringResource(R.string.git_media_conflict_title),
                subtitle = conflictSubtitle,
                icon = LomoIcons.SyncProblem,
                enabled = !running,
                onClick = onOpenConflicts,
            )
        }
    }
}

internal data class GitMediaSyncHost(
    val uiState: GitMediaSyncUiState,
    val openProviderPicker: () -> Unit,
    val openConflicts: () -> Unit,
)

@Composable
internal fun rememberGitMediaSyncHost(
    viewModel: SettingsGitMediaSyncViewModel = injectedKoinViewModel(),
): GitMediaSyncHost {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var showProviders by rememberSaveable { mutableStateOf(false) }
    var showConflicts by rememberSaveable { mutableStateOf(false) }
    GitMediaSyncDialogs(
        uiState = uiState,
        showProviders = showProviders,
        showConflicts = showConflicts,
        onDismissProviders = { showProviders = false },
        onDismissConflicts = { showConflicts = false },
        onSelectProvider = viewModel::select,
        onLoadConflicts = viewModel::loadConflicts,
        onChooseConflict = viewModel::chooseConflict,
    )
    return GitMediaSyncHost(
        uiState = uiState,
        openProviderPicker = { showProviders = true },
        openConflicts = {
            viewModel.loadConflicts()
            showConflicts = true
        },
    )
}

@Composable
internal fun GitMediaSyncDialogs(
    uiState: GitMediaSyncUiState,
    showProviders: Boolean,
    showConflicts: Boolean,
    onDismissProviders: () -> Unit,
    onDismissConflicts: () -> Unit,
    onSelectProvider: (GitMediaSyncProvider) -> Unit,
    onLoadConflicts: (UInt) -> Unit,
    onChooseConflict: (MediaConflictDialogState.Ready, String, GitMediaConflictChoice) -> Unit,
) {
    if (showProviders) {
        val options = GitMediaSyncProvider.entries.toImmutableList()
        val labels = options.associateWith { candidate -> stringResource(candidate.labelRes()) }
        SelectionDialog(
            title = stringResource(R.string.git_media_sync_title),
            description = stringResource(R.string.git_media_sync_explanation),
            options = options,
            currentSelection = uiState.provider,
            onSelect = { candidate ->
                onSelectProvider(candidate)
                onDismissProviders()
            },
            onDismiss = onDismissProviders,
            labelProvider = { candidate -> labels[candidate].orEmpty() },
        )
    }
    if (showConflicts) {
        val conflictState = uiState.interaction.conflicts
        AlertDialog(
            onDismissRequest = onDismissConflicts,
            title = { Text(stringResource(R.string.git_media_conflict_title)) },
            text = {
                MediaConflictList(
                    state = conflictState,
                    onLoadMore = onLoadConflicts,
                    onChoose = onChooseConflict,
                )
            },
            confirmButton = {
                LomoTextButton(onClick = onDismissConflicts) {
                    Text(stringResource(R.string.action_close))
                }
            },
            dismissButton =
            if (conflictState is MediaConflictDialogState.Failed) {
                {
                    LomoTextButton(onClick = { onLoadConflicts(0u) }) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            } else {
                null
            },
        )
    }
}

@Composable
private fun MediaConflictList(
    state: MediaConflictDialogState,
    onLoadMore: (UInt) -> Unit,
    onChoose: (MediaConflictDialogState.Ready, String, GitMediaConflictChoice) -> Unit,
) {
    when (state) {
        MediaConflictDialogState.Idle, MediaConflictDialogState.Loading ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
            ) {
                ExpressiveLoadingIndicator(modifier = Modifier.size(DIALOG_LOADING_INDICATOR_SIZE))
                Text(
                    text = stringResource(R.string.git_media_conflict_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

        MediaConflictDialogState.Failed ->
            Text(
                text = stringResource(R.string.git_media_conflict_load_failed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )

        is MediaConflictDialogState.Ready -> {
            Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall)) {
                val headerTextRes =
                    if (state.paths.isEmpty()) {
                        R.string.git_media_conflict_empty
                    } else {
                        R.string.git_media_conflict_apply
                    }
                Text(
                    text = stringResource(headerTextRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.paths.isNotEmpty()) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = CONFLICT_LIST_MAX_HEIGHT),
                        verticalArrangement = Arrangement.spacedBy(AppSpacing.Small),
                    ) {
                        items(state.paths, key = { it }) { path ->
                            Surface(
                                shape = AppShapes.Medium,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(AppSpacing.MediumSmall),
                                    verticalArrangement = Arrangement.spacedBy(AppSpacing.Small),
                                ) {
                                    Text(
                                        text = path,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small),
                                    ) {
                                        LomoOutlinedButton(
                                            onClick = { onChoose(state, path, GitMediaConflictChoice.KeepLocal) },
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.git_media_conflict_keep_local),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        LomoOutlinedButton(
                                            onClick = { onChoose(state, path, GitMediaConflictChoice.KeepRemote) },
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.git_media_conflict_keep_remote),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        state.nextCursor?.let { next ->
                            item {
                                LomoTextButton(
                                    onClick = { onLoadMore(next) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(stringResource(R.string.git_media_conflict_next))
                                }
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
