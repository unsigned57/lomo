package com.lomo.app.feature.search

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.domain.model.MemoSearchMode
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.common.LomoModeCapsule
import com.lomo.ui.component.common.LomoModeOption
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.util.LocalAppHapticFeedback

/**
 * Determines whether the floating search mode capsule should be visible.
 *
 * Contract:
 * - Hidden when on the search page without software keyboard active.
 * - Visible when the IME is active and no query text has been typed.
 * - Hidden after typing begins (query text non-empty), when IME hides, or when bars hide.
 */
internal fun isSearchModeCapsuleVisible(
    isBarsVisible: Boolean,
    isImeVisible: Boolean,
    hasQueryText: Boolean,
): Boolean = isBarsVisible && isImeVisible && !hasQueryText

/**
 * Material 3 Expressive floating search mode capsule.
 * Positioned above the software keyboard / bottom navigation bar for effortless thumb reach.
 */
@Composable
internal fun SearchModeFloatingCapsule(
    searchMode: MemoSearchMode,
    onToggleSearchMode: () -> Unit,
    modifier: Modifier = Modifier,
    appearanceFraction: () -> Float = { 1f },
) {
    val isFuzzy = searchMode == MemoSearchMode.Fuzzy
    val haptic = LocalAppHapticFeedback.current
    val modeDescription =
        stringResource(
            if (isFuzzy) {
                R.string.search_mode_switch_to_fulltext
            } else {
                R.string.search_mode_switch_to_fuzzy
            },
        )

    LomoModeCapsule(
        modifier = modifier.semantics { contentDescription = modeDescription },
        appearanceFraction = appearanceFraction,
    ) {
        LomoModeOption(
            selected = !isFuzzy,
            icon = LomoIcons.Search,
            label = stringResource(R.string.search_mode_fulltext),
            onClick = {
                if (isFuzzy) {
                    haptic.medium()
                    onToggleSearchMode()
                }
            },
        )
        LomoModeOption(
            selected = isFuzzy,
            icon = LomoIcons.ManageSearch,
            label = stringResource(R.string.search_mode_fuzzy),
            modifier = Modifier.benchmarkAnchor(BenchmarkAnchorContract.SEARCH_MODE_TOGGLE),
            onClick = {
                if (!isFuzzy) {
                    haptic.medium()
                    onToggleSearchMode()
                }
            },
        )
    }
}
