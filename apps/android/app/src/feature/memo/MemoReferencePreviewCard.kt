package com.lomo.app.feature.memo

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lomo.app.R
import com.lomo.app.feature.main.MemoUiMapper
import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.presentation.markdown.MemoMarkdownMediaContent
import com.lomo.app.presentation.markdown.MemoMarkdownMediaPresentationResolver
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.markdown.MarkdownRenderContractException
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoSheetTokens
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.common.shimmerBrush
import com.lomo.ui.component.markdown.MarkdownRenderer
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.text.LocalMemoTextActions
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CancellationException
import org.koin.compose.koinInject

private const val REFERENCE_SINGLE_MAX_BLOCKS = 8
private const val REFERENCE_MULTI_MAX_BLOCKS = 3
private const val REFERENCE_FALLBACK_SINGLE_LINES = 10
private const val REFERENCE_FALLBACK_MULTI_LINES = 4
private const val SKELETON_LABEL_WIDTH = 0.36f
private const val SKELETON_BODY_WIDTH = 0.94f
private const val SKELETON_LAST_LINE_WIDTH = 0.64f

private sealed interface ReferencePreviewState {
    data object Loading : ReferencePreviewState
    data object Missing : ReferencePreviewState
    data object Failed : ReferencePreviewState
    sealed interface Readable : ReferencePreviewState {
        val timestamp: String
    }

    data class Rendered(val uiModel: MemoUiModel) : Readable {
        override val timestamp: String get() = uiModel.memo.displayTimestamp()
    }

    data class PlainText(override val timestamp: String, val content: String) : Readable
}

@Composable
internal fun ReferencePreviewCard(
    id: String,
    single: Boolean,
    rootDirectory: String?,
    imageDirectory: String?,
    imageMap: MediaLocations,
    onJump: (String) -> Unit,
    onQuote: (String) -> Unit,
) {
    val queries = koinInject<MemoQueryRepository>()
    val memoUiMapper = koinInject<MemoUiMapper>()
    val haptic = LocalAppHapticFeedback.current
    var previewState by remember(id) { mutableStateOf<ReferencePreviewState>(ReferencePreviewState.Loading) }

    LaunchedEffect(id, queries, memoUiMapper, rootDirectory, imageDirectory, imageMap) {
        previewState = try {
            val memo = queries.getMemoById(id)?.takeUnless { it.isDeleted || it.isPending }
            if (memo == null) {
                ReferencePreviewState.Missing
            } else {
                try {
                    val uiModel = memoUiMapper.mapToUiModel(
                        memo = memo,
                        rootPath = rootDirectory,
                        imagePath = imageDirectory,
                        imageMap = imageMap,
                    )
                    ReferencePreviewState.Rendered(uiModel)
                } catch (_: MarkdownRenderContractException) {
                    ReferencePreviewState.PlainText(memo.displayTimestamp(), memo.content)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ReferencePreviewState.Failed
        }
    }

    val layoutMotion = LocalLomoMotion.current.layout
    Card(
        modifier = Modifier.fillMaxWidth().animateContentSize(layoutMotion.defaultSpatialSpec()),
        shape = LomoSheetTokens.TileShape,
        colors = CardDefaults.cardColors(containerColor = LomoSheetTokens.tileSurfaceColor(MaterialTheme.colorScheme)),
    ) {
        Crossfade(
            targetState = previewState,
            animationSpec = layoutMotion.defaultEffectsSpec(),
            modifier = Modifier.fillMaxWidth(),
            label = "ReferencePreviewCardState",
        ) { current ->
            when (current) {
                ReferencePreviewState.Loading -> ReferencePreviewCardSkeleton()

                ReferencePreviewState.Missing -> ReferencePreviewStatusRow(
                    icon = LomoIcons.SearchOff,
                    message = stringResource(R.string.reference_missing_item),
                    isError = false,
                )

                ReferencePreviewState.Failed -> ReferencePreviewStatusRow(
                    icon = LomoIcons.Error,
                    message = stringResource(R.string.reference_failed),
                    isError = true,
                )

                is ReferencePreviewState.Readable -> {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.action_jump)) {
                                haptic.medium()
                                onJump(id)
                            }
                            .padding(horizontal = AppSpacing.Medium)
                            .padding(top = AppSpacing.ExtraSmall, bottom = AppSpacing.Medium),
                        verticalArrangement = Arrangement.spacedBy(AppSpacing.ExtraSmall),
                    ) {
                        ReferenceCardTopBar(
                            timestamp = current.timestamp,
                            onQuote = {
                                haptic.medium()
                                onQuote(id)
                            },
                            onJump = {
                                haptic.medium()
                                onJump(id)
                            },
                        )
                        when (current) {
                            is ReferencePreviewState.Rendered -> ReferenceRenderedPreviewBody(current.uiModel, single)

                            is ReferencePreviewState.PlainText -> Text(
                                text = current.content,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = if (single) {
                                    REFERENCE_FALLBACK_SINGLE_LINES
                                } else {
                                    REFERENCE_FALLBACK_MULTI_LINES
                                },
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReferenceRenderedPreviewBody(uiModel: MemoUiModel, single: Boolean) {
    CompositionLocalProvider(LocalMemoTextActions provides null) {
        MarkdownRenderer(
            document = uiModel.renderDocument,
            modifier = Modifier.fillMaxWidth(),
            maxVisibleBlocks = if (single) REFERENCE_SINGLE_MAX_BLOCKS else REFERENCE_MULTI_MAX_BLOCKS,
            mediaPresentationResolver = MemoMarkdownMediaPresentationResolver,
            mediaContent = { presentation -> MemoMarkdownMediaContent(presentation) },
        )
    }
    if (uiModel.tags.isNotEmpty()) {
        ReferenceCardTagPills(tags = uiModel.tags)
    }
}

@Composable
private fun ReferenceCardTopBar(timestamp: String, onQuote: () -> Unit, onJump: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.ExtraSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = timestamp.replace('_', '-'),
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        LomoTextButton(onClick = onQuote) {
            Text(stringResource(R.string.reference_create))
        }
        LomoIconButton(onClick = onJump) {
            LomoIcon(
                icon = LomoIcons.ArrowOutward,
                contentDescription = stringResource(R.string.action_jump),
                tint = colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReferenceCardTagPills(tags: ImmutableList<String>) {
    val colorScheme = MaterialTheme.colorScheme
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        tags.forEach { tag ->
            Surface(
                color = colorScheme.secondaryContainer,
                shape = AppShapes.Full,
            ) {
                Text(
                    text = "#$tag",
                    style = MaterialTheme.typography.labelSmall,
                    color = colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun ReferencePreviewCardSkeleton() {
    val brush = shimmerBrush()
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.Medium, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.fillMaxWidth(SKELETON_LABEL_WIDTH).height(12.dp).background(brush, AppShapes.Full))
        Box(Modifier.fillMaxWidth(SKELETON_BODY_WIDTH).height(16.dp).background(brush, AppShapes.Full))
        Box(Modifier.fillMaxWidth(SKELETON_LAST_LINE_WIDTH).height(16.dp).background(brush, AppShapes.Full))
    }
}

@Composable
private fun ReferencePreviewStatusRow(icon: LomoIcons, message: String, isError: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LomoIcon(
            icon = icon,
            contentDescription = null,
            tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
