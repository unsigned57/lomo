package com.lomo.app.feature.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lomo.app.R
import com.lomo.domain.model.WorkspaceLayoutHealth
import com.lomo.domain.model.WorkspaceLayoutMigrationPhase
import com.lomo.domain.model.WorkspaceLayoutMigrationProgress
import com.lomo.ui.component.common.ExpressiveContainedLoadingIndicator
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoButton
import com.lomo.ui.component.common.LomoModalBottomSheet
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.common.rememberModalSheetPresentation
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback

private val SHEET_LOADING_INDICATOR_SIZE = 18.dp
private val SHEET_DONE_ICON_SIZE = 28.dp

private enum class WorkspaceLayoutSheetPhase {
    Checking,
    Options,
    Confirm,
    Migrating,
    Done,
    Failed,
    Closed,
}

private fun resolveWorkspaceLayoutSheetPhase(
    state: WorkspaceLayoutUiState,
    confirming: Boolean,
): WorkspaceLayoutSheetPhase = when (state) {
    is WorkspaceLayoutUiState.Migrating -> WorkspaceLayoutSheetPhase.Migrating

    is WorkspaceLayoutUiState.Options -> when {
        state is WorkspaceLayoutUiState.Ready && state.migrationCompleted -> WorkspaceLayoutSheetPhase.Done
        confirming && !state.health.canChoose -> WorkspaceLayoutSheetPhase.Confirm
        else -> WorkspaceLayoutSheetPhase.Options
    }

    is WorkspaceLayoutUiState.Failed -> WorkspaceLayoutSheetPhase.Failed

    WorkspaceLayoutUiState.Closed -> WorkspaceLayoutSheetPhase.Closed

    is WorkspaceLayoutUiState.Summary,
    is WorkspaceLayoutUiState.Checking,
    -> WorkspaceLayoutSheetPhase.Checking
}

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
    val presentation = rememberModalSheetPresentation(
        confirmValueChange = { value -> !migrating || value != SheetValue.Hidden },
    )
    val layoutMotion = LocalLomoMotion.current.layout
    val phase = resolveWorkspaceLayoutSheetPhase(state, confirming)
    LomoModalBottomSheet(
        onDismissRequest = { if (!migrating) onDismiss() },
        sheetState = presentation.sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged(presentation::onContentMeasured)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppSpacing.Large, vertical = AppSpacing.Small),
        ) {
            AnimatedContent(
                targetState = phase,
                transitionSpec = {
                    fadeIn(layoutMotion.defaultEffectsSpec()) togetherWith
                        fadeOut(layoutMotion.fastEffectsSpec())
                },
                label = "WorkspaceLayoutSheetPhase",
            ) { targetPhase ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AppSpacing.Medium),
                ) {
                    WorkspaceLayoutPhaseContent(
                        phase = targetPhase,
                        state = state,
                        onDismiss = onDismiss,
                        onChoose = onChoose,
                        onReview = { confirming = true },
                        onCancelConfirm = { confirming = false },
                        onConfirmMigrate = {
                            confirming = false
                            onConfirmMigrate()
                        },
                        onRetry = onRetry,
                    )
                }
            }
            Spacer(modifier = Modifier.height(AppSpacing.Small))
        }
    }
}

@Composable
private fun ColumnScope.WorkspaceLayoutPhaseContent(
    phase: WorkspaceLayoutSheetPhase,
    state: WorkspaceLayoutUiState,
    onDismiss: () -> Unit,
    onChoose: (Boolean) -> Unit,
    onReview: () -> Unit,
    onCancelConfirm: () -> Unit,
    onConfirmMigrate: () -> Unit,
    onRetry: () -> Unit,
) {
    when (phase) {
        WorkspaceLayoutSheetPhase.Migrating ->
            (state as? WorkspaceLayoutUiState.Migrating)?.let { WorkspaceLayoutMigratingBody(it.progress) }

        WorkspaceLayoutSheetPhase.Done -> WorkspaceLayoutMigrationDoneBody(onDone = onDismiss)

        WorkspaceLayoutSheetPhase.Confirm ->
            (state as? WorkspaceLayoutUiState.Options)?.let {
                WorkspaceLayoutConfirmBody(
                    health = it.health,
                    onConfirm = onConfirmMigrate,
                    onCancel = onCancelConfirm,
                )
            }

        WorkspaceLayoutSheetPhase.Options ->
            (state as? WorkspaceLayoutUiState.Options)?.let {
                WorkspaceLayoutOptions(
                    options = it,
                    onChoose = onChoose,
                    onReview = onReview,
                )
            }

        WorkspaceLayoutSheetPhase.Failed -> WorkspaceLayoutMigrationFailedBody(
            onRetry = onRetry,
            onClose = onDismiss,
        )

        WorkspaceLayoutSheetPhase.Closed -> Unit

        WorkspaceLayoutSheetPhase.Checking -> Row(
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
    val componentMotion = LocalLomoMotion.current.component
    val haptic = LocalAppHapticFeedback.current
    val containerColor by animateColorAsState(
        targetValue = if (selected) colors.secondaryContainer else colors.surfaceContainerHigh,
        animationSpec = componentMotion.fastEffectsSpec(),
        label = "LayoutOptionContainerColor",
    )
    val iconTint by animateColorAsState(
        targetValue = if (selected) colors.primary else colors.onSurfaceVariant,
        animationSpec = componentMotion.fastEffectsSpec(),
        label = "LayoutOptionIconTint",
    )
    val descriptionColor by animateColorAsState(
        targetValue = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        animationSpec = componentMotion.fastEffectsSpec(),
        label = "LayoutOptionDescriptionColor",
    )
    Surface(
        shape = AppShapes.LargeIncreased,
        color = containerColor,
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
                tint = iconTint,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AppSpacing.ExtraSmall)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = descriptionColor,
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
        val animatedFraction by animateFloatAsState(
            targetValue = fraction,
            animationSpec = LocalLomoMotion.current.component.defaultEffectsSpec(),
            label = "WorkspaceLayoutMigrationProgress",
        )
        ExpressiveContainedLoadingIndicator(
            progress = { animatedFraction },
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    } else {
        ExpressiveContainedLoadingIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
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
