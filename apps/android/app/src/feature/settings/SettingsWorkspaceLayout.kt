package com.lomo.app.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.R
import com.lomo.domain.model.WorkspaceLayoutHealth
import com.lomo.domain.model.WorkspaceLayoutMigrationPhase
import com.lomo.domain.model.WorkspaceLayoutMigrationProgress
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.usecase.ObserveWorkspaceSessionUseCase
import com.lomo.domain.usecase.WorkspaceLayoutUseCase
import com.lomo.ui.component.settings.PreferenceItem
import com.lomo.ui.icon.LomoIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

private const val MIGRATION_PROGRESS_POLL_MS = 200L

internal sealed interface WorkspaceLayoutUiState {
    val generation: Long?
    val sharded: Boolean?

    data object Closed : WorkspaceLayoutUiState {
        override val generation: Long? = null
        override val sharded: Boolean? = null
    }

    data class Summary(override val sharded: Boolean, override val generation: Long) : WorkspaceLayoutUiState

    data class Checking(override val sharded: Boolean, override val generation: Long) : WorkspaceLayoutUiState

    sealed interface Options : WorkspaceLayoutUiState {
        val health: WorkspaceLayoutHealth
        override val sharded: Boolean
        override val generation: Long
    }

    data class Choosing(
        override val sharded: Boolean,
        override val generation: Long,
        override val health: WorkspaceLayoutHealth,
    ) : Options

    data class Migrating(
        val progress: WorkspaceLayoutMigrationProgress,
        override val sharded: Boolean,
        override val generation: Long,
    ) : WorkspaceLayoutUiState

    data class Ready(
        override val health: WorkspaceLayoutHealth,
        override val generation: Long,
        val migrationCompleted: Boolean = false,
    ) : Options {
        override val sharded: Boolean get() = health.sharded
    }

    data class Failed(override val sharded: Boolean, override val generation: Long) : WorkspaceLayoutUiState
}

internal fun WorkspaceLayoutUiState.showsManualFolders(): Boolean = sharded == false

private fun WorkspaceMount.writableGeneration(): Long? = if (admitsProjectionWrites) authority?.generation else null

internal class SettingsWorkspaceLayoutViewModel(
    private val layout: WorkspaceLayoutUseCase,
    private val session: ObserveWorkspaceSessionUseCase,
) : ViewModel() {
    private var operationJob: Job? = null
    private val mutableState = MutableStateFlow<WorkspaceLayoutUiState>(WorkspaceLayoutUiState.Closed)
    val state: StateFlow<WorkspaceLayoutUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            session.mount.map { it.writableGeneration() }.distinctUntilChanged().collect { generation ->
                operationJob?.cancel()
                operationJob = null
                mutableState.value = if (generation == null) {
                    WorkspaceLayoutUiState.Closed
                } else {
                    WorkspaceLayoutUiState.Summary(session.mount.value.attachments.yearly, generation)
                }
            }
        }
    }

    fun inspect() {
        val mount = session.mount.value
        val generation = mount.writableGeneration() ?: return
        if (operationJob?.isActive == true) return
        runOperation(WorkspaceLayoutUiState.Checking(mount.attachments.yearly, generation)) {
            WorkspaceLayoutUiState.Ready(layout.inspect(), generation)
        }
    }

    fun choose(sharded: Boolean) {
        val current = mutableState.value
        if (current.sharded == sharded) return
        if (current is WorkspaceLayoutUiState.Choosing) {
            mutableState.value = current.copy(sharded = sharded)
            return
        }
        if (current !is WorkspaceLayoutUiState.Ready || !current.health.canChoose) return
        runOperation(WorkspaceLayoutUiState.Choosing(sharded, current.generation, current.health)) {
            // A SAF request may already be writing the preference. Serialize it with the
            // latest tap so an earlier completion cannot undo a newer choice.
            var saved = current.health
            var pending = mutableState.value
            while (pending is WorkspaceLayoutUiState.Choosing && pending.sharded != saved.sharded) {
                layout.chooseInitial(current.generation, pending.sharded)
                currentCoroutineContext().ensureActive()
                saved = saved.copy(sharded = pending.sharded)
                pending = mutableState.value
            }
            WorkspaceLayoutUiState.Ready(saved, current.generation)
        }
    }

    fun migrate() {
        val ready = mutableState.value as? WorkspaceLayoutUiState.Ready ?: return
        if (ready.health.canChoose || ready.migrationCompleted) return
        val migrating = WorkspaceLayoutUiState.Migrating(
            progress = WorkspaceLayoutMigrationProgress(phase = WorkspaceLayoutMigrationPhase.SCANNING),
            sharded = ready.sharded,
            generation = ready.generation,
        )
        runOperation(migrating) {
            val health = coroutineScope {
                val poller = launch { reportProgress(migrating) }
                try {
                    layout.migrate(ready.generation)
                } finally {
                    poller.cancel()
                }
            }
            WorkspaceLayoutUiState.Ready(health, ready.generation, migrationCompleted = true)
        }
    }

    private suspend fun reportProgress(migration: WorkspaceLayoutUiState.Migrating) {
        while (currentCoroutineContext().isActive) {
            delay(MIGRATION_PROGRESS_POLL_MS)
            val progress = layout.migrationProgress()
            if (progress.phase != WorkspaceLayoutMigrationPhase.IDLE) {
                mutableState.value = migration.copy(progress = progress)
            }
        }
    }

    fun acknowledgeMigrationCompleted() {
        val ready = mutableState.value as? WorkspaceLayoutUiState.Ready ?: return
        if (ready.migrationCompleted) mutableState.value = ready.copy(migrationCompleted = false)
    }

    private fun runOperation(working: WorkspaceLayoutUiState, operation: suspend () -> WorkspaceLayoutUiState.Ready) {
        val generation = checkNotNull(working.generation)
        if (session.mount.value.writableGeneration() != generation) return
        mutableState.value = working
        operationJob = viewModelScope.launch {
            val result = try {
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Workspace layout operation failed")
                WorkspaceLayoutUiState.Failed(session.mount.value.attachments.yearly, generation)
            }
            currentCoroutineContext().ensureActive()
            if (session.mount.value.writableGeneration() == generation) mutableState.value = result
        }
    }
}

@Composable
internal fun WorkspaceLayoutModeSection(state: WorkspaceLayoutUiState, viewModel: SettingsWorkspaceLayoutViewModel) {
    var showPicker by rememberSaveable(state.generation) { mutableStateOf(false) }
    val subtitle = when (state) {
        WorkspaceLayoutUiState.Closed -> R.string.workspace_layout_wait
        is WorkspaceLayoutUiState.Failed -> R.string.workspace_layout_failed_generic
        is WorkspaceLayoutUiState.Migrating -> R.string.workspace_layout_migrating
        else -> if (state.sharded == true) R.string.workspace_layout_dated else R.string.workspace_layout_flat
    }
    PreferenceItem(
        title = stringResource(R.string.workspace_layout_title),
        subtitle = stringResource(subtitle),
        icon = LomoIcons.AccountTree,
        enabled = state != WorkspaceLayoutUiState.Closed,
        showChevron = state != WorkspaceLayoutUiState.Closed,
        onClick = {
            showPicker = true
            viewModel.inspect()
        },
    )
    if (showPicker && state != WorkspaceLayoutUiState.Closed) {
        WorkspaceLayoutSheet(
            state = state,
            onDismiss = {
                viewModel.acknowledgeMigrationCompleted()
                showPicker = false
            },
            onChoose = {
                viewModel.choose(it)
                showPicker = false
            },
            onConfirmMigrate = viewModel::migrate,
            onRetry = viewModel::inspect,
        )
    }
}
