package com.lomo.app.feature.memo

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.memoBodyTextStyle
import com.lomo.ui.util.LocalAppHapticFeedback

private const val MATCH_CONTEXT = 8
private const val MAX_CANDIDATE_PREVIEW_TAGS = 3
private const val INLINE_ROWS_WITH_KEYBOARD = 2
private const val INLINE_ROWS_WITHOUT_KEYBOARD = 5
private val LOADING_LINE_HEIGHT = 2.dp
private val ACTION_CAPSULE_CLEARANCE = 72.dp

private val WHITESPACE_RUN = Regex("""\s+""")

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
internal fun InlineReferenceSuggestions(
    query: String,
    results: LazyPagingItems<ReferenceSearchCandidate>,
    busy: Boolean,
    insertFailed: Boolean,
    onSelect: (ReferenceSearchCandidate) -> Unit,
    onExpand: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = AppSpacing.ExtraSmall)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = AppSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.ExtraSmall),
        ) {
            Text(
                text = stringResource(
                    if (query.isBlank()) R.string.reference_recent_memos else R.string.reference_search_results,
                ),
                style = MaterialTheme.typography.labelLarge,
                color = colors.primary,
                modifier = Modifier.weight(1f),
            )
            LomoIconButton(onClick = onExpand, enabled = !busy) {
                LomoIcon(LomoIcons.Search, stringResource(R.string.reference_search_more))
            }
            LomoIconButton(onClick = onClose, enabled = !busy) {
                LomoIcon(LomoIcons.Close, stringResource(R.string.action_close))
            }
        }
        ReferenceCandidateList(
            query = query,
            results = results,
            compact = true,
            mode = ReferenceInsertMode.Link,
            busy = busy,
            insertFailed = insertFailed,
            onSelect = onSelect,
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ReferenceCandidateList(
    query: String,
    results: LazyPagingItems<ReferenceSearchCandidate>,
    mode: ReferenceInsertMode,
    compact: Boolean,
    busy: Boolean,
    insertFailed: Boolean,
    onSelect: (ReferenceSearchCandidate) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val state = results.loadState
    val refreshing = state.refresh is LoadState.Loading
    val failed = state.refresh is LoadState.Error || state.append is LoadState.Error || state.prepend is LoadState.Error
    val searching = query.isNotBlank()
    val height = if (compact) {
        val rows = if (WindowInsets.isImeVisible) {
            INLINE_ROWS_WITH_KEYBOARD
        } else {
            results.itemCount.coerceIn(INLINE_ROWS_WITH_KEYBOARD, INLINE_ROWS_WITHOUT_KEYBOARD)
        }
        Modifier.height(inlineRowHeight() * rows + LOADING_LINE_HEIGHT)
    } else {
        Modifier.fillMaxHeight()
    }
    val anchor = if (compact) {
        BenchmarkAnchorContract.REFERENCE_SUGGESTIONS
    } else {
        BenchmarkAnchorContract.REFERENCE_RESULTS
    }
    Column(Modifier.fillMaxWidth().then(height).benchmarkAnchor(anchor)) {
        Box(Modifier.fillMaxWidth().height(LOADING_LINE_HEIGHT)) {
            if (busy || refreshing) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (insertFailed) {
            Text(
                text = stringResource(R.string.reference_failed),
                color = colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(AppSpacing.Small),
            )
        }
        key(results) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else AppSpacing.Small),
                contentPadding = if (compact) {
                    PaddingValues()
                } else {
                    PaddingValues(
                        top = AppSpacing.MediumSmall,
                        bottom = ACTION_CAPSULE_CLEARANCE,
                    )
                },
            ) {
                items(count = results.itemCount, key = results.itemKey { it.memo.id }) { index ->
                    val candidate = results[index] ?: return@items
                    ReferenceCandidateRow(
                        candidate = candidate,
                        compact = compact,
                        query = query,
                        enabled = !busy && !refreshing,
                        mode = mode,
                        onSelect = { onSelect(candidate) },
                    )
                }
                when {
                    failed -> item(key = "failed") {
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
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.Small),
                        )
                    }

                    !refreshing && results.itemCount == 0 -> item(key = "empty") {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = if (compact) 14.dp else 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(
                                    if (searching) R.string.reference_no_matches else R.string.reference_empty_recent,
                                ),
                                color = colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun inlineRowHeight() = with(LocalDensity.current) {
    val typography = MaterialTheme.typography
    val lines = typography.labelMedium.lineHeight.toDp() + typography.memoBodyTextStyle().lineHeight.toDp()
    (lines + AppSpacing.Small * 2 + 2.dp).coerceAtLeast(56.dp)
}

@Composable
private fun ReferenceCandidateRow(
    candidate: ReferenceSearchCandidate,
    compact: Boolean,
    query: String,
    enabled: Boolean,
    mode: ReferenceInsertMode,
    onSelect: () -> Unit,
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
        modifier = Modifier.fillMaxWidth(),
        shape = if (compact) AppShapes.Medium else AppShapes.LargeIncreased,
        color = if (compact) Color.Transparent else colors.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().clickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = stringResource(
                    if (mode ==
                        ReferenceInsertMode.Link
                    ) {
                        R.string.reference_insert_link
                    } else {
                        R.string.reference_insert_quote
                    },
                ),
            ) {
                haptic.light()
                onSelect()
            }.then(
                if (compact) {
                    Modifier.height(inlineRowHeight()).padding(horizontal = AppSpacing.Small)
                } else {
                    Modifier.padding(AppSpacing.Medium)
                },
            ),
            verticalArrangement = Arrangement.spacedBy(
                if (compact) 2.dp else AppSpacing.Small,
                Alignment.CenterVertically,
            ),
        ) {
            ReferenceCandidateMetadataRow(candidate = candidate)
            Text(
                text = highlighted,
                style = MaterialTheme.typography.memoBodyTextStyle(),
                color = colors.onSurface,
                maxLines = if (compact) 1 else 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ReferenceCandidateMetadataRow(candidate: ReferenceSearchCandidate) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small),
    ) {
        Text(
            text = candidate.memo.displayTimestamp(),
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        if (candidate.tags.isNotEmpty()) {
            Spacer(modifier = Modifier.width(2.dp))
            Text(
                text = candidate.tags.take(MAX_CANDIDATE_PREVIEW_TAGS).joinToString("  ") { "#$it" },
                style = MaterialTheme.typography.labelMedium,
                color = colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
