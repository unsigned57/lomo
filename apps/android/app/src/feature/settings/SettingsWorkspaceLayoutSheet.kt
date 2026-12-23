package com.lomo.app.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lomo.app.R
import com.lomo.domain.model.WorkspaceLayoutHealth
import com.lomo.domain.model.WorkspaceLayoutMigrationPhase
import com.lomo.domain.model.WorkspaceLayoutMigrationProgress
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoButton
import com.lomo.ui.component.common.LomoModalBottomSheet
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.util.LocalAppHapticFeedback

private val SHEET_LOADING_INDICATOR_SIZE = 18.dp
private val SHEET_DONE_ICON_SIZE = 28.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceLayoutSheet(
    state: WorkspaceLayoutUiState,
    onDismiss: () -> Unit,
    onChoose: (Boolean) -> Unit,
    onConfirmMigrate: () -> Unit,
    onRetry: () -> Unit,
) {
    val migrating by rememberUpdatedState(state is WorkspaceLayoutUiState.Migrating)
    var confirming by rememberSaveable { mutableStateOf(false) }
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Expanded,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = { !migrating },
    )
    LomoModalBottomSheet(
        onDismissRequest = { if (!migrating) onDismiss() },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppSpacing.Large, vertical = AppSpacing.Small),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.Medium),
        ) {
            when (val current = state) {
                is WorkspaceLayoutUiState.Migrating -> WorkspaceLayoutMigratingBody(current.progress)

                is WorkspaceLayoutUiState.Options -> when {
                    current is WorkspaceLayoutUiState.Ready && current.migrationCompleted ->
                        WorkspaceLayoutMigrationDoneBody(onDone = onDismiss)

                    confirming && !current.health.canChoose -> WorkspaceLayoutConfirmBody(
                        health = current.health,
                        onConfirm = {
                            confirming = false
                            onConfirmMigrate()
                        },
                        onCancel = { confirming = false },
                    )

                    else -> WorkspaceLayoutOptions(
                        options = current,
                        onChoose = onChoose,
                        onReview = { confirming = true },
                    )
                }

                is WorkspaceLayoutUiState.Failed -> WorkspaceLayoutMigrationFailedBody(
                    onRetry = onRetry,
                    onClose = onDismiss,
                )

                WorkspaceLayoutUiState.Closed -> Unit

                is WorkspaceLayoutUiState.Summary,
                is WorkspaceLayoutUiState.Checking,
                -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
                    ) {
                        ExpressiveLoadingIndicator(modifier = Modifier.size(SHEET_LOADING_INDICATOR_SIZE))
                        Text(
                            text = stringResource(R.string.workspace_layout_checking),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(AppSpacing.Small))
        }
    }
}

@Composable
private fun ColumnScope.WorkspaceLayoutOptions(
    options: WorkspaceLayoutUiState.Options,
    onChoose: (Boolean) -> Unit,
    onReview: () -> Unit,
) {
    var sharded by rememberSaveable(options.generation, options.sharded) { mutableStateOf(options.sharded) }
    val committed = !options.health.canChoose
    val locked = committed && sharded
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.workspace_layout_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f),
        )
        if (options is WorkspaceLayoutUiState.Choosing) {
            ExpressiveLoadingIndicator(modifier = Modifier.size(SHEET_LOADING_INDICATOR_SIZE))
        }
    }
    Column(
        modifier = Modifier.selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(AppSpacing.Small),
    ) {
        LayoutOption(
            title = stringResource(R.string.workspace_layout_flat),
            description = stringResource(
                if (locked) R.string.workspace_layout_locked_hint else R.string.workspace_layout_flat_short,
            ),
            icon = LomoIcons.FolderOpen,
            selected = !sharded,
            enabled = !locked,
            onClick = { sharded = false },
        )
        LayoutOption(
            title = stringResource(R.string.workspace_layout_dated),
            description = stringResource(R.string.workspace_layout_dated_short),
            icon = LomoIcons.CalendarMonth,
            selected = sharded,
            enabled = true,
            onClick = { if (committed) onReview() else sharded = true },
        )
    }
    when {
        locked -> LomoTextButton(onClick = onReview) {
            Text(stringResource(R.string.workspace_layout_consolidate))
        }

        committed -> Text(
            text = stringResource(
                if (options.health.shouldMigrate) {
                    R.string.workspace_layout_recommended
                } else {
                    R.string.workspace_layout_review
                },
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )

        else -> {
            Text(
                text = stringResource(R.string.workspace_layout_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            LomoButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = sharded != options.sharded,
                onClick = { onChoose(sharded) },
            ) {
                Text(stringResource(R.string.workspace_layout_apply))
            }
        }
    }
}

@Composable
private fun LayoutOption(
    title: String,
    description: String,
    icon: LomoIcons,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalAppHapticFeedback.current
    Surface(
        shape = AppShapes.LargeIncreased,
        color = if (selected) colors.secondaryContainer else colors.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) {
                    if (!selected) {
                        haptic.medium()
                        onClick()
                    }
                }.padding(AppSpacing.Medium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
        ) {
            LomoIcon(
                icon = icon,
                contentDescription = null,
                tint = if (selected) colors.primary else colors.onSurfaceVariant,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AppSpacing.ExtraSmall)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                )
            }
            if (enabled) {
                RadioButton(selected = selected, onClick = null)
            } else {
                LomoIcon(icon = LomoIcons.Lock, contentDescription = null, tint = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ColumnScope.WorkspaceLayoutConfirmBody(
    health: WorkspaceLayoutHealth,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val isConsolidate = health.sharded
    Text(
        text = stringResource(
            if (isConsolidate) {
                R.string.workspace_layout_consolidate
            } else {
                R.string.workspace_layout_migrate_sheet_title
            },
        ),
        style = MaterialTheme.typography.titleLarge,
    )
    if (!isConsolidate && (health.rootJournals > 0L || health.flatImages > 0L)) {
        Text(
            text = stringResource(
                R.string.workspace_layout_migrate_counts,
                health.rootJournals,
                health.flatImages,
            ),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Text(
        text = stringResource(
            if (isConsolidate) {
                R.string.workspace_layout_sharded
            } else {
                R.string.workspace_layout_legacy
            },
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small, Alignment.End),
    ) {
        LomoTextButton(onClick = onCancel) {
            Text(stringResource(R.string.action_cancel))
        }
        LomoButton(onClick = onConfirm) {
            Text(
                stringResource(
                    if (isConsolidate) {
                        R.string.workspace_layout_consolidate
                    } else {
                        R.string.workspace_layout_migrate
                    },
                ),
            )
        }
    }
}

@Composable
private fun ColumnScope.WorkspaceLayoutMigratingBody(progress: WorkspaceLayoutMigrationProgress) {
    Text(
        text = stringResource(R.string.workspace_layout_migrating),
        style = MaterialTheme.typography.titleLarge,
    )
    Text(
        text = formatMigrationPhaseText(progress),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val fraction = progress.fraction
    if (fraction != null) {
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ColumnScope.WorkspaceLayoutMigrationDoneBody(onDone: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall),
    ) {
        LomoIcon(
            icon = LomoIcons.CheckCircleFilled,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(SHEET_DONE_ICON_SIZE),
        )
        Text(
            text = stringResource(R.string.workspace_layout_migrate_done),
            style = MaterialTheme.typography.titleMedium,
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        LomoButton(onClick = onDone) {
            Text(stringResource(R.string.action_close))
        }
    }
}

@Composable
private fun ColumnScope.WorkspaceLayoutMigrationFailedBody(onRetry: () -> Unit, onClose: () -> Unit) {
    Text(
        text = stringResource(R.string.workspace_layout_title),
        style = MaterialTheme.typography.titleLarge,
    )
    Text(
        text = stringResource(R.string.workspace_layout_failed_generic),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small, Alignment.End),
    ) {
        LomoTextButton(onClick = onClose) {
            Text(stringResource(R.string.action_close))
        }
        LomoButton(onClick = onRetry) {
            Text(stringResource(R.string.action_retry))
        }
    }
}

@Composable
private fun formatMigrationPhaseText(progress: WorkspaceLayoutMigrationProgress): String = when (progress.phase) {
    WorkspaceLayoutMigrationPhase.IDLE,
    WorkspaceLayoutMigrationPhase.SCANNING,
    -> stringResource(R.string.workspace_layout_migrate_phase_scanning)

    WorkspaceLayoutMigrationPhase.PLANNING -> stringResource(
        R.string.workspace_layout_migrate_phase_planning,
        progress.completed,
        progress.total,
    )

    WorkspaceLayoutMigrationPhase.COPYING_MEDIA -> stringResource(
        R.string.workspace_layout_migrate_phase_copying_media,
        progress.completed,
        progress.total,
    )

    WorkspaceLayoutMigrationPhase.UPDATING_NOTES -> stringResource(
        R.string.workspace_layout_migrate_phase_updating_notes,
        progress.completed,
        progress.total,
    )

    WorkspaceLayoutMigrationPhase.CLEANING_UP -> stringResource(
        R.string.workspace_layout_migrate_phase_cleaning_up,
        progress.completed,
        progress.total,
    )

    WorkspaceLayoutMigrationPhase.REBUILDING_INDEX ->
        stringResource(R.string.workspace_layout_migrate_phase_rebuilding)
}
