package com.lomo.app.feature.memo

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.R
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.provider.MediaLocations
import com.lomo.app.provider.MediaResolver
import com.lomo.domain.repository.MemoReferenceLink
import com.lomo.domain.repository.MemoReferenceRepository
import com.lomo.ui.component.common.ExpressiveLoadingIndicator
import com.lomo.ui.component.common.LomoFilledTonalButton
import com.lomo.ui.component.common.LomoModalBottomSheet
import com.lomo.ui.component.common.LomoSheetTokens
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.common.rememberModalSheetPresentation
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private val REFERENCE_PREVIEW_HEIGHT = 184.dp
private val REFERENCE_LIST_MAX_HEIGHT = 480.dp
private const val MAX_LOADING_PREVIEWS = 3

internal fun formatReferenceLinkSubtitle(link: MemoReferenceLink): String {
    val file = link.target.substringBefore('#').substringAfterLast('/').removeSuffix(".md")
    val time = link.target.substringAfter('#', "")
    return if (time.isBlank()) file else "${file.replace('_', '-')} $time"
}

private sealed interface ReferenceFeedState {
    data object Loading : ReferenceFeedState
    data object Failed : ReferenceFeedState
    data class Loaded(
        val ids: ImmutableList<String>,
        val total: Int,
        val isLoadingMore: Boolean = false,
        val loadMoreFailed: Boolean = false,
    ) : ReferenceFeedState {
        val hasMore: Boolean
            get() = ids.size < total
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReferenceSheet(
    target: ReferenceLookup,
    onDismiss: () -> Unit,
    onJump: (String) -> Unit,
    onQuote: (String) -> Unit,
) {
    val repository = koinInject<MemoReferenceRepository>()
    val appConfig = koinInject<AppConfigStateProvider>()
    val mediaResolver = koinInject<MediaResolver>()
    val rootDirectory by appConfig.rootDirectory.collectAsStateWithLifecycle()
    val imageDirectory by appConfig.imageDirectory.collectAsStateWithLifecycle()
    val imageMap by mediaResolver.imageMap.collectAsStateWithLifecycle()
    val presentation = rememberModalSheetPresentation()
    val scope = rememberCoroutineScope()

    var retryToken by remember(target) { mutableIntStateOf(0) }
    var state by remember(target, retryToken) { mutableStateOf<ReferenceFeedState>(ReferenceFeedState.Loading) }

    LaunchedEffect(target, retryToken) {
        state = ReferenceFeedState.Loading
        state = try {
            val page = repository.references(target.memoId, target.link, 0)
            ReferenceFeedState.Loaded(ids = page.ids.distinct().toImmutableList(), total = page.total)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ReferenceFeedState.Failed
        }
    }

    val onLoadMore: () -> Unit = {
        val current = state as? ReferenceFeedState.Loaded
        if (current != null && current.hasMore && !current.isLoadingMore) {
            state = current.copy(isLoadingMore = true, loadMoreFailed = false)
            scope.launch {
                val offset = current.ids.size
                state = try {
                    val page = repository.references(target.memoId, target.link, offset)
                    val merged = (current.ids + page.ids).distinct().toImmutableList()
                    val reachedEnd = page.ids.isEmpty()
                    ReferenceFeedState.Loaded(
                        ids = merged,
                        total = if (reachedEnd) merged.size else page.total,
                        isLoadingMore = false,
                        loadMoreFailed = false,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    current.copy(isLoadingMore = false, loadMoreFailed = true)
                }
            }
        }
    }

    LomoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = presentation.sheetState,
    ) {
        Column(
            modifier =
            Modifier
                .fillMaxWidth()
                .onSizeChanged(presentation::onContentMeasured)
                .padding(horizontal = 20.dp, vertical = 4.dp)
                .padding(bottom = 24.dp),
        ) {
            val loaded = state as? ReferenceFeedState.Loaded
            ReferenceSheetHeader(
                target = target,
                total = loaded?.total,
            )
            Spacer(modifier = Modifier.height(14.dp))
            ReferenceSheetBody(
                state = state,
                target = target,
                rootDirectory = rootDirectory,
                imageDirectory = imageDirectory,
                imageMap = imageMap,
                onRetry = { retryToken += 1 },
                onLoadMore = onLoadMore,
                onJump = onJump,
                onQuote = onQuote,
            )
        }
    }
}

@Composable
private fun ReferenceSheetHeader(target: ReferenceLookup, total: Int?) {
    val isBacklinks = target.link == null
    val title = when {
        isBacklinks -> {
            val count = total ?: target.expectedCount
            pluralStringResource(R.plurals.reference_backlinks, count, count)
        }

        total != null && total > 1 -> stringResource(R.string.reference_choices_title)

        else -> stringResource(R.string.reference_original)
    }
    val subtitle = when {
        target.link != null && total != null && total > 1 -> stringResource(R.string.reference_choices)
        target.link != null && total == 0 -> formatReferenceLinkSubtitle(target.link)
        else -> null
    }
    Column(
        modifier = Modifier.fillMaxWidth().animateContentSize(LocalLomoMotion.current.layout.defaultSpatialSpec()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ReferenceSheetBody(
    state: ReferenceFeedState,
    target: ReferenceLookup,
    rootDirectory: String?,
    imageDirectory: String?,
    imageMap: MediaLocations,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onJump: (String) -> Unit,
    onQuote: (String) -> Unit,
) {
    // Keep the sheet anchor fixed while IDs and individual preview bodies arrive.
    val height = (REFERENCE_PREVIEW_HEIGHT * target.expectedCount).coerceAtMost(REFERENCE_LIST_MAX_HEIGHT)
    val motion = LocalLomoMotion.current.layout
    AnimatedContent(
        targetState = state,
        contentKey = { it::class },
        contentAlignment = Alignment.Center,
        modifier = Modifier.fillMaxWidth().height(height),
        transitionSpec = {
            fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
        },
        label = "ReferenceSheetContent",
    ) { current ->
        when (current) {
            ReferenceFeedState.Loading -> ReferenceSheetLoadingState(target.expectedCount)

            ReferenceFeedState.Failed -> ReferenceSheetErrorState(onRetry = onRetry)

            is ReferenceFeedState.Loaded -> if (current.ids.isEmpty()) {
                ReferenceSheetEmptyState(backlinks = target.link == null)
            } else {
                ReferenceSheetLoadedList(
                    state = current,
                    rootDirectory = rootDirectory,
                    imageDirectory = imageDirectory,
                    imageMap = imageMap,
                    onLoadMore = onLoadMore,
                    onJump = onJump,
                    onQuote = onQuote,
                )
            }
        }
    }
}

@Composable
private fun ReferenceSheetLoadedList(
    state: ReferenceFeedState.Loaded,
    rootDirectory: String?,
    imageDirectory: String?,
    imageMap: MediaLocations,
    onLoadMore: () -> Unit,
    onJump: (String) -> Unit,
    onQuote: (String) -> Unit,
) {
    val single = state.total == 1
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(state.ids, key = { it }) { id ->
            ReferencePreviewCard(
                id = id,
                single = single,
                rootDirectory = rootDirectory,
                imageDirectory = imageDirectory,
                imageMap = imageMap,
                onJump = onJump,
                onQuote = onQuote,
            )
        }
        when {
            state.loadMoreFailed -> item(key = "load-more-failed") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.Small),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.reference_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(modifier = Modifier.width(AppSpacing.Small))
                    LomoTextButton(onClick = onLoadMore) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            }

            state.hasMore -> item(key = "load-more") {
                LaunchedEffect(state.ids.size) { onLoadMore() }
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ExpressiveLoadingIndicator(modifier = Modifier.size(28.dp))
                }
            }
        }
    }
}

@Composable
private fun ReferenceSheetLoadingState(count: Int) {
    val loading = stringResource(R.string.reference_loading)
    Column(
        modifier = Modifier.fillMaxSize().semantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        repeat(count.coerceIn(1, MAX_LOADING_PREVIEWS)) {
            Surface(
                shape = LomoSheetTokens.TileShape,
                color = LomoSheetTokens.tileSurfaceColor(MaterialTheme.colorScheme),
            ) {
                ReferencePreviewCardSkeleton()
            }
        }
    }
}

@Composable
private fun ReferenceSheetEmptyState(backlinks: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = CircleShape,
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                LomoIcon(
                    icon = LomoIcons.SearchOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Text(
            text = stringResource(if (backlinks) R.string.reference_backlinks_empty else R.string.reference_missing),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ReferenceSheetErrorState(onRetry: () -> Unit) {
    val haptic = LocalAppHapticFeedback.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            shape = CircleShape,
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                LomoIcon(
                    icon = LomoIcons.Error,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Text(
            text = stringResource(R.string.reference_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
