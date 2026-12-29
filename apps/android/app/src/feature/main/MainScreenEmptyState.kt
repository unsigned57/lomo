package com.lomo.app.feature.main

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.common.LomoButton
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.util.LocalAppHapticFeedback

/**
 * P2-008 Refactor: Extracted EmptyState from MainScreen.kt
 */
@Composable
internal fun MainEmptyState(searchQuery: String, hasDirectory: Boolean, onSettings: () -> Unit) {
    val content = resolveMainEmptyStateContent(searchQuery, hasDirectory)

    com.lomo.ui.component.common.EmptyState(
        icon = content.icon,
        title = content.title,
        description = content.subtitle,
        modifier = Modifier.benchmarkAnchor(BenchmarkAnchorContract.MAIN_EMPTY),
        action =
        if (!hasDirectory) {
            { MainEmptyStateSettingsAction(onSettings = onSettings) }
        } else {
            null
        },
    )
}

@Composable
private fun MainEmptyStateSettingsAction(onSettings: () -> Unit) {
    val haptic = LocalAppHapticFeedback.current
    LomoButton(
        onClick = {
            haptic.medium()
            onSettings()
        },
    ) {
        Text(
            androidx.compose.ui.res
                .stringResource(com.lomo.app.R.string.action_go_to_settings),
        )
    }
}

@Composable
private fun resolveMainEmptyStateContent(searchQuery: String, hasDirectory: Boolean): MainEmptyStateContent = when {
    !hasDirectory -> {
        MainEmptyStateContent(
            icon = LomoIcons.NoteAdd,
            title =
            androidx.compose.ui.res
                .stringResource(com.lomo.app.R.string.empty_no_directory_title),
            subtitle =
            androidx.compose.ui.res
                .stringResource(com.lomo.app.R.string.empty_no_directory_subtitle),
        )
    }

    searchQuery.isNotBlank() -> {
        MainEmptyStateContent(
            icon = LomoIcons.Search,
            title =
            androidx.compose.ui.res
                .stringResource(com.lomo.app.R.string.empty_no_matches_title),
            subtitle =
            androidx.compose.ui.res
                .stringResource(com.lomo.app.R.string.empty_no_matches_subtitle),
        )
    }

    else -> {
        MainEmptyStateContent(
            icon = LomoIcons.NoteAdd,
            title =
            androidx.compose.ui.res
                .stringResource(com.lomo.app.R.string.empty_no_memos_title),
            subtitle =
            androidx.compose.ui.res
                .stringResource(com.lomo.app.R.string.empty_no_memos_subtitle),
        )
    }
}

private data class MainEmptyStateContent(val icon: LomoIcons, val title: String, val subtitle: String)
