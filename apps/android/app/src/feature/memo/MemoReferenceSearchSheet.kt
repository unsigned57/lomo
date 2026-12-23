package com.lomo.app.feature.memo

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.paging.compose.LazyPagingItems
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.domain.model.MemoSearchMode
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoModeCapsule
import com.lomo.ui.component.common.LomoModeOption
import com.lomo.ui.component.input.InputSheetPicker
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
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
): InputSheetPicker.Search {
    var insertion by remember { mutableStateOf(ReferenceInsertMode.Link) }
    val haptic = LocalAppHapticFeedback.current
    return InputSheetPicker.Search(
        query = search,
        hint = stringResource(R.string.reference_picker_hint),
        benchmarkTag = BenchmarkAnchorContract.REFERENCE_SEARCH,
        leading = {
            LomoIconButton(onClick = onDismiss, enabled = !busy) {
                LomoIcon(LomoIcons.ArrowBack, stringResource(R.string.back))
            }
        },
        trailing = {
            if (search.text.isNotEmpty()) {
                LomoIconButton(onClick = { search.edit { replace(0, length, "") } }, enabled = !busy) {
                    LomoIcon(LomoIcons.Close, stringResource(R.string.cd_clear_search))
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
                results = results,
                mode = insertion,
                compact = false,
                busy = busy,
                insertFailed = insertFailed,
                onSelect = { onSelect(it, insertion) },
            )
            LomoModeCapsule(Modifier.align(Alignment.BottomCenter).padding(bottom = AppSpacing.ExtraSmall)) {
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
