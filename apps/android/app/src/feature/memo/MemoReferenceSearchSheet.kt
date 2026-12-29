package com.lomo.app.feature.memo

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.paging.compose.LazyPagingItems
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.domain.model.MemoSearchMode
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoModeCapsule
import com.lomo.ui.component.common.LomoModeOption
import com.lomo.ui.component.input.InputSheetPicker
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback

@Composable
internal fun rememberReferenceSearchPanel(
    search: TextFieldState,
    searchMode: MemoSearchMode,
    onSearchModeChange: (MemoSearchMode) -> Unit,
    results: LazyPagingItems<ReferenceSearchCandidate>,
    busy: Boolean,
    insertFailed: Boolean,
    onSelect: (ReferenceSearchCandidate, ReferenceInsertMode) -> Unit,
    onDismiss: () -> Unit,
): InputSheetPicker {
    var insertion by remember { mutableStateOf(ReferenceInsertMode.Link) }
    val haptic = LocalAppHapticFeedback.current
    val componentMotion = LocalLomoMotion.current.component
    val capsuleAppearance = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        capsuleAppearance.animateTo(
            targetValue = 1f,
            animationSpec = componentMotion.defaultSpatialSpec(),
        )
    }
    return InputSheetPicker(
        query = search,
        hint = stringResource(R.string.reference_picker_hint),
        benchmarkTag = BenchmarkAnchorContract.REFERENCE_SEARCH,
        leading = {
            LomoIconButton(onClick = onDismiss, enabled = !busy) {
                LomoIcon(LomoIcons.ArrowBack, stringResource(R.string.back))
            }
        },
        trailing = {
            if (busy) {
                ExpressiveLoadingIndicator(
                    modifier = Modifier.padding(horizontal = 12.dp).size(20.dp),
                )
            } else {
                AnimatedVisibility(
                    visible = search.text.isNotEmpty(),
                    enter = fadeIn(componentMotion.fastEffectsSpec()),
                    exit = fadeOut(componentMotion.fastEffectsSpec()),
                ) {
                    LomoIconButton(onClick = { search.edit { replace(0, length, "") } }) {
                        LomoIcon(LomoIcons.Close, stringResource(R.string.cd_clear_search))
                    }
                }
            }
            val fuzzy = searchMode == MemoSearchMode.Fuzzy
            LomoIconButton(
                enabled = !busy,
                onClick = {
                    haptic.light()
                    onSearchModeChange(if (fuzzy) MemoSearchMode.Fulltext else MemoSearchMode.Fuzzy)
                },
            ) {
                LomoIcon(
                    icon = LomoIcons.ManageSearch,
                    contentDescription = stringResource(
                        if (fuzzy) R.string.search_mode_switch_to_fulltext else R.string.search_mode_switch_to_fuzzy,
                    ),
                    tint = if (fuzzy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        onDismiss = onDismiss,
    ) {
        Box(Modifier.fillMaxSize()) {
            ReferenceCandidateList(
                query = search.text.toString(),
                searchMode = searchMode,
                results = results,
                mode = insertion,
                busy = busy,
                insertFailed = insertFailed,
                onSwitchToFuzzy = {
                    haptic.light()
                    onSearchModeChange(MemoSearchMode.Fuzzy)
                },
                onSelect = { onSelect(it, insertion) },
            )
            LomoModeCapsule(
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = AppSpacing.ExtraSmall),
                appearanceFraction = { capsuleAppearance.value },
            ) {
                ReferenceInsertMode.entries.forEach { mode ->
                    LomoModeOption(
                        selected = insertion == mode,
                        icon = if (mode == ReferenceInsertMode.Link) LomoIcons.Link else LomoIcons.Notes,
                        label = stringResource(
                            if (mode ==
                                ReferenceInsertMode.Link
                            ) {
                                R.string.reference_insert_link
                            } else {
                                R.string.reference_insert_quote
                            },
                        ),
                        onClick = {
                            if (mode != insertion && !busy) {
                                haptic.light()
                                insertion = mode
                            }
                        },
                    )
                }
            }
        }
    }
}
