package com.lomo.app.feature.memo

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.domain.model.MemoSearchMode
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.common.ExpressiveContainedLoadingIndicator
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoFilledTonalButton
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.theme.memoBodyTextStyle
import com.lomo.ui.util.LocalAppHapticFeedback

private const val MATCH_CONTEXT = 8
private const val MAX_CANDIDATE_PREVIEW_TAGS = 3
private val ACTION_CAPSULE_CLEARANCE = 72.dp
private val STATUS_BADGE_SIZE = 48.dp
private val STATUS_ICON_SIZE = 22.dp
private val APPEND_LOADING_SIZE = 28.dp

private val WHITESPACE_RUN = Regex("""\s+""")

private enum class ReferenceCandidateListPhase {
    Loading,
    Error,
    Empty,
    Results,
}

private fun resolveReferenceCandidateListPhase(
    refreshing: Boolean,
    refreshFailed: Boolean,
    itemCount: Int,
): ReferenceCandidateListPhase = when {
    refreshing && itemCount == 0 -> ReferenceCandidateListPhase.Loading
    refreshFailed && itemCount == 0 -> ReferenceCandidateListPhase.Error
    !refreshing && itemCount == 0 -> ReferenceCandidateListPhase.Empty
    else -> ReferenceCandidateListPhase.Results
}

internal fun extractReferenceCandidatePreviewText(plainText: String, rawContent: String): String {
    val source = plainText.ifBlank { rawContent }
    return source
        .lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .joinToString(separator = " ")
        .replace(WHITESPACE_RUN, " ")
        .trim()
}

internal fun buildReferenceHighlightAnnotatedString(
    text: String,
    query: String,
    highlightBackground: Color,
    highlightForeground: Color,
): AnnotatedString {
    val tokens = query.trim().split(WHITESPACE_RUN).filter(String::isNotEmpty).distinct()
    if (tokens.isEmpty() || text.isEmpty()) return AnnotatedString(text)

    // Match in the original string. Lowercasing can change UTF-16 offsets (for example İ).
    var first = Int.MAX_VALUE
    for (token in tokens) {
        val found = text.indexOf(token, ignoreCase = true)
        if (found in 0 until first) first = found
    }
    if (first == Int.MAX_VALUE) return AnnotatedString(text)
    val boundary = (first - MATCH_CONTEXT).coerceAtLeast(0)
    val start = if (boundary > 0 && text[boundary].isLowSurrogate()) boundary - 1 else boundary
    val excerpt = if (start == 0) text else "…" + text.substring(start)
    val ranges = mutableListOf<IntRange>()
    for (token in tokens) {
        var cursor = 0
        while (cursor < excerpt.length) {
            val found = excerpt.indexOf(token, cursor, ignoreCase = true)
            if (found < 0) break
            ranges += found until (found + token.length)
            cursor = found + token.length
        }
    }

    val highlightStyle = SpanStyle(
        background = highlightBackground,
        color = highlightForeground,
        fontWeight = FontWeight.SemiBold,
    )
    return AnnotatedString.Builder(excerpt).apply {
        for (range in ranges) {
            addStyle(highlightStyle, range.first, range.last + 1)
        }
    }.toAnnotatedString()
}

@Composable
internal fun ReferenceCandidateList(
    query: String,
    searchMode: MemoSearchMode,
    results: LazyPagingItems<ReferenceSearchCandidate>,
    mode: ReferenceInsertMode,
    busy: Boolean,
    insertFailed: Boolean,
    onSwitchToFuzzy: () -> Unit,
    onSelect: (ReferenceSearchCandidate) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val layoutMotion = LocalLomoMotion.current.layout
    val state = results.loadState
    val refreshing = state.refresh is LoadState.Loading
    val refreshFailed = state.refresh is LoadState.Error
    val searching = query.isNotBlank()
    val phase = resolveReferenceCandidateListPhase(refreshing, refreshFailed, results.itemCount)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .benchmarkAnchor(BenchmarkAnchorContract.REFERENCE_RESULTS),
    ) {
        if (insertFailed) {
            Surface(
                color = colorScheme.errorContainer,
                shape = AppShapes.Medium,
                modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.Small),
            ) {
                Text(
                    text = stringResource(R.string.reference_failed),
                    color = colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = AppSpacing.MediumSmall, vertical = AppSpacing.Small),
                )
            }
        }
        AnimatedContent(
            targetState = phase,
            transitionSpec = {
                fadeIn(layoutMotion.defaultEffectsSpec()) togetherWith
                    fadeOut(layoutMotion.fastEffectsSpec())
            },
            modifier = Modifier.fillMaxSize(),
            label = "ReferenceCandidateListPhase",
        ) { targetPhase ->
            when (targetPhase) {
                ReferenceCandidateListPhase.Loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    ExpressiveContainedLoadingIndicator()
                }

                ReferenceCandidateListPhase.Error -> ReferenceCandidateErrorState(onRetry = results::retry)

                ReferenceCandidateListPhase.Empty -> ReferenceCandidateEmptyState(
                    searching = searching,
                    searchMode = searchMode,
                    onSwitchToFuzzy = onSwitchToFuzzy,
                )

                ReferenceCandidateListPhase.Results -> ReferenceCandidateResultsContent(
                    query = query,
                    searching = searching,
                    refreshing = refreshing,
                    results = results,
                    mode = mode,
                    busy = busy,
                    onSelect = onSelect,
                )
            }
        }
    }
}

@Composable
private fun ReferenceCandidateResultsContent(
    query: String,
    searching: Boolean,
    refreshing: Boolean,
    results: LazyPagingItems<ReferenceSearchCandidate>,
    mode: ReferenceInsertMode,
    busy: Boolean,
    onSelect: (ReferenceSearchCandidate) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motion = LocalLomoMotion.current.layout
    val state = results.loadState
    val appendFailed = state.append is LoadState.Error || state.prepend is LoadState.Error
    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.Small),
            contentPadding = PaddingValues(
                top = AppSpacing.ExtraSmall,
                bottom = ACTION_CAPSULE_CLEARANCE,
            ),
        ) {
            if (searching) {
                item(key = "matches") {
                    Text(
                        text = stringResource(R.string.reference_search_results),
                        style = MaterialTheme.typography.labelLarge,
                        color = colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(count = results.itemCount, key = results.itemKey { it.memo.id }) { index ->
                val candidate = results[index] ?: return@items
                ReferenceCandidateRow(
                    candidate = candidate,
                    query = query,
                    enabled = !busy && !refreshing,
                    mode = mode,
                    onSelect = { onSelect(candidate) },
                    modifier = Modifier.animateItem(
                        fadeInSpec = motion.defaultEffectsSpec(),
                        placementSpec = motion.defaultSpatialSpec(),
                        fadeOutSpec = motion.fastEffectsSpec(),
                    ),
                )
            }
            when {
                appendFailed -> item(key = "failed") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.Small),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.reference_failed),
                            modifier = Modifier.weight(1f),
                            color = colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        LomoTextButton(onClick = results::retry) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                }

                state.append is LoadState.Loading -> item(key = "load-more") {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.MediumSmall),
                        contentAlignment = Alignment.Center,
                    ) {
                        ExpressiveLoadingIndicator(modifier = Modifier.size(APPEND_LOADING_SIZE))
                    }
                }
            }
        }
        if (refreshing) {
            ExpressiveContainedLoadingIndicator(modifier = Modifier.align(Alignment.TopCenter))
        }
    }
}

@Composable
private fun ReferenceCandidateEmptyState(searching: Boolean, searchMode: MemoSearchMode, onSwitchToFuzzy: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = AppSpacing.Large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall, Alignment.CenterVertically),
    ) {
        Surface(
            color = colorScheme.surfaceContainerHighest,
            shape = CircleShape,
            modifier = Modifier.size(STATUS_BADGE_SIZE),
        ) {
            Box(contentAlignment = Alignment.Center) {
                LomoIcon(
                    icon = if (searching) LomoIcons.SearchOff else LomoIcons.Notes,
                    contentDescription = null,
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(STATUS_ICON_SIZE),
                )
            }
        }
        Text(
            text = stringResource(
                if (searching) R.string.reference_no_matches else R.string.reference_empty_recent,
            ),
            color = colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        if (searching && searchMode == MemoSearchMode.Fulltext) {
            LomoFilledTonalButton(onClick = onSwitchToFuzzy) {
                LomoIcon(
                    icon = LomoIcons.ManageSearch,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.search_mode_switch_to_fuzzy))
            }
        }
    }
}

@Composable
private fun ReferenceCandidateErrorState(onRetry: () -> Unit) {
    val haptic = LocalAppHapticFeedback.current
    val colorScheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = AppSpacing.Large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AppSpacing.MediumSmall, Alignment.CenterVertically),
    ) {
        Surface(
            color = colorScheme.errorContainer,
            shape = CircleShape,
            modifier = Modifier.size(STATUS_BADGE_SIZE),
        ) {
            Box(contentAlignment = Alignment.Center) {
                LomoIcon(
                    icon = LomoIcons.Error,
                    contentDescription = null,
                    tint = colorScheme.onErrorContainer,
                    modifier = Modifier.size(STATUS_ICON_SIZE),
                )
            }
        }
        Text(
            text = stringResource(R.string.reference_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        LomoFilledTonalButton(
            onClick = {
                haptic.medium()
                onRetry()
            },
        ) {
            LomoIcon(icon = LomoIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(text = stringResource(R.string.action_retry))
        }
    }
}

@Composable
private fun ReferenceCandidateRow(
    candidate: ReferenceSearchCandidate,
    query: String,
    enabled: Boolean,
    mode: ReferenceInsertMode,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalAppHapticFeedback.current
    val colors = MaterialTheme.colorScheme
    val highlighted = remember(candidate.previewText, query, colors) {
        buildReferenceHighlightAnnotatedString(
            candidate.previewText,
            query,
            colors.tertiaryContainer,
            colors.onTertiaryContainer,
        )
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = AppShapes.LargeIncreased,
        color = if (candidate.memo.isPinned) colors.surfaceContainer else colors.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = stringResource(
                        if (mode == ReferenceInsertMode.Link) {
                            R.string.reference_insert_link
                        } else {
                            R.string.reference_insert_quote
                        },
                    ),
                ) {
                    haptic.light()
                    onSelect()
                }
                .padding(AppSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.Small, Alignment.CenterVertically),
        ) {
            ReferenceCandidateMetadataRow(candidate)
            Text(
                text = highlighted,
                style = MaterialTheme.typography.memoBodyTextStyle(),
                color = colors.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ReferenceCandidateMetadataRow(candidate: ReferenceSearchCandidate) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small),
    ) {
        Text(
            text = candidate.memo.displayTimestamp().replace('_', '-'),
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        if (candidate.tags.isNotEmpty()) {
            Text(
                text = candidate.tags.take(MAX_CANDIDATE_PREVIEW_TAGS).joinToString("  ") { "#$it" },
                style = MaterialTheme.typography.labelMedium,
                color = colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}
