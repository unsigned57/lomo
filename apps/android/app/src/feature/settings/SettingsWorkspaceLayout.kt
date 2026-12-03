package com.lomo.app.feature.settings

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.lomo.app.R
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.WorkspaceLayoutHealth
import com.lomo.domain.usecase.WorkspaceLayoutUseCase
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.settings.PreferenceItem
import com.lomo.ui.icon.LomoIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface WorkspaceLayoutUiState {
    data object Closed : WorkspaceLayoutUiState
    data object Checking : WorkspaceLayoutUiState
    data object Migrating : WorkspaceLayoutUiState
    data class Ready(val health: WorkspaceLayoutHealth) : WorkspaceLayoutUiState
    data class Failed(val detail: String) : WorkspaceLayoutUiState
}

internal class SettingsWorkspaceLayoutViewModel(private val layout: WorkspaceLayoutUseCase) : ViewModel() {
    private val mutableState = MutableStateFlow<WorkspaceLayoutUiState>(WorkspaceLayoutUiState.Closed)
    val state: StateFlow<WorkspaceLayoutUiState> = mutableState.asStateFlow()

    fun inspect() = run(WorkspaceLayoutUiState.Checking, layout::inspect)

    fun migrate() = run(WorkspaceLayoutUiState.Migrating, layout::migrate)

    private fun run(working: WorkspaceLayoutUiState, operation: suspend () -> WorkspaceLayoutHealth) {
        val current = mutableState.value
        if (current == WorkspaceLayoutUiState.Checking || current == WorkspaceLayoutUiState.Migrating) return
        mutableState.value = working
        viewModelScope.launch {
            try {
                mutableState.value = WorkspaceLayoutUiState.Ready(operation())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.value = WorkspaceLayoutUiState.Failed(error.message ?: error.javaClass.simpleName)
            }
        }
    }
}

@Composable
internal fun WorkspaceLayoutPreference(
    enabled: Boolean,
    viewModel: SettingsWorkspaceLayoutViewModel = injectedKoinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showDialog by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(viewModel) { viewModel.inspect() }
    val recommended = (state as? WorkspaceLayoutUiState.Ready)?.run { health.shouldMigrate } == true
    PreferenceItem(
        title = stringResource(R.string.workspace_layout_title),
        subtitle = stringResource(
            if (recommended) R.string.workspace_layout_recommended else R.string.workspace_layout_subtitle,
        ),
        icon = LomoIcons.AccountTree,
        enabled = enabled,
        onClick = {
            viewModel.inspect()
            showDialog = true
        },
    )
    if (showDialog) {
        val current = state
        val health = (current as? WorkspaceLayoutUiState.Ready)?.health
        val migrating = current == WorkspaceLayoutUiState.Migrating
        AlertDialog(
            onDismissRequest = { if (!migrating) showDialog = false },
            title = { Text(stringResource(R.string.workspace_layout_title)) },
            text = { Text(workspaceLayoutDescription(current)) },
            confirmButton = {
                if (health?.sharded == false) {
                    LomoTextButton(
                        onClick = viewModel::migrate,
                    ) { Text(stringResource(R.string.workspace_layout_migrate)) }
                }
            },
            dismissButton = {
                if (!migrating) {
                    LomoTextButton(onClick = { showDialog = false }) { Text(stringResource(R.string.action_cancel)) }
                }
            },
        )
    }
}

@Composable
private fun workspaceLayoutDescription(state: WorkspaceLayoutUiState): String = when (state) {
    WorkspaceLayoutUiState.Closed, WorkspaceLayoutUiState.Checking -> stringResource(R.string.workspace_layout_checking)

    WorkspaceLayoutUiState.Migrating -> stringResource(R.string.workspace_layout_migrating)

    is WorkspaceLayoutUiState.Failed -> stringResource(R.string.workspace_layout_failed, state.detail)

    is WorkspaceLayoutUiState.Ready -> {
        val health = state.health
        if (health.sharded) {
            stringResource(R.string.workspace_layout_sharded)
        } else {
            stringResource(
                if (health.shouldMigrate) R.string.workspace_layout_large else R.string.workspace_layout_legacy,
                health.rootJournals,
                health.flatImages,
            )
        }
    }
}
