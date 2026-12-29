package com.lomo.ui.component.card

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import com.lomo.ui.component.markdown.MarkdownIrRenderer
import com.lomo.ui.component.markdown.MarkdownPresentationPolicy
import com.lomo.ui.text.MemoTextSelectionRegistrar
import com.lomo.ui.text.MemoTextSelectionScope

private const val COLLAPSED_PREVIEW_MAX_ITEMS = 12

@Composable
internal fun MemoCardBodyContent(
    collapsedPreviewMode: MemoCardCollapsedPreviewMode,
    collapsedSummary: String,
    processedContent: String,
    isExpanded: Boolean,
    isCollapsedPreview: Boolean,
    clampHeight: Boolean,
    bodyTransitionMode: MemoCardBodyTransitionMode,
    state: MemoCardBodyState,
) {
    val bodyContent: @Composable (MemoTextSelectionRegistrar?) -> Unit = { selectionRegistrar ->
        when (bodyTransitionMode) {
            MemoCardBodyTransitionMode.Snap -> {
                MemoCardBodyStateContent(
                    visualState =
                    resolveMemoCardBodyVisualState(
                        isExpanded = !isCollapsedPreview,
                        collapsedPreviewMode = collapsedPreviewMode,
                    ),
                    collapsedSummary = collapsedSummary,
                    clampHeight = clampHeight,
                    state = state,
                    selectionRegistrar = selectionRegistrar,
                )
            }

            MemoCardBodyTransitionMode.StateContentTransform -> {
                val targetVisualState =
                    resolveMemoCardBodyVisualState(
                        isExpanded = isExpanded,
                        collapsedPreviewMode =
                        resolveMemoCardBodyCollapsedTargetPreviewMode(
                            bodyTransitionMode = bodyTransitionMode,
                            currentPreviewMode = collapsedPreviewMode,
                            hasProcessedContent = processedContent.isNotBlank(),
                            collapsedSummary = collapsedSummary,
                        ),
                    )
                MemoCardBodyStateContent(
                    visualState = targetVisualState,
                    collapsedSummary = collapsedSummary,
                    clampHeight = clampHeight,
                    state = state,
                    selectionRegistrar = selectionRegistrar,
                )
            }
        }
    }

    MemoTextSelectionScope(
        enabled = state.allowFreeTextCopy,
        modifier = Modifier.fillMaxWidth(),
    ) { selectionRegistrar ->
        bodyContent(selectionRegistrar)
    }
}

@Composable
private fun MemoCardBodyStateContent(
    visualState: MemoCardBodyVisualState,
    collapsedSummary: String,
    clampHeight: Boolean,
    state: MemoCardBodyState,
    selectionRegistrar: MemoTextSelectionRegistrar?,
) {
    if (visualState == MemoCardBodyVisualState.CollapsedSummary) {
        MemoCardCollapsedBody {
            MemoCardCollapsedSummary(
                collapsedSummary = collapsedSummary,
                allowFreeTextCopy = state.allowFreeTextCopy,
                onBodyClick = state.onBodyClick,
                onLongClick = state.onLongClick,
                selectionRegistrar = selectionRegistrar,
            )
        }
        return
    }

    // Expanded and CollapsedMarkdownPreview share a single MarkdownIrRenderer slot so expanding,
    // collapsing, or toggling todos never disposes and recreates the markdown subtree.
    val isCollapsedPreview = visualState == MemoCardBodyVisualState.CollapsedMarkdownPreview
    val needsOverflowProbe = isCollapsedPreview || clampHeight
    Box(
        modifier =
        if (isCollapsedPreview) {
            Modifier
                .fillMaxWidth()
                .heightIn(max = MemoCardTokens.CollapsedBodyMaxHeight)
                .clipToBounds()
        } else {
            Modifier.fillMaxWidth()
        },
    ) {
        MemoCardMarkdownContent(
            state = state,
            needsOverflowProbe = needsOverflowProbe,
            selectionRegistrar = selectionRegistrar,
        )
        if (isCollapsedPreview) {
            MemoCardCollapsedOverlay()
        }
    }
}

@Composable
private fun MemoCardCollapsedBody(content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier =
        Modifier
            .fillMaxWidth()
            .heightIn(max = MemoCardTokens.CollapsedBodyMaxHeight)
            .clipToBounds(),
    ) {
        content()
        MemoCardCollapsedOverlay()
    }
}

@Composable
private fun MemoCardMarkdownContent(
    state: MemoCardBodyState,
    needsOverflowProbe: Boolean,
    selectionRegistrar: MemoTextSelectionRegistrar?,
) {
    val density = LocalDensity.current
    val collapsedHeightPx = with(density) { MemoCardTokens.CollapsedBodyMaxHeight.roundToPx() }
    val probeMarginPx = with(density) { MemoCardTokens.CollapsedBodyOverlayHeight.roundToPx() }
    val totalItems = state.presentationPlan?.run { items.size } ?: state.renderDocument.blocks.size
    val truncatedItems = needsOverflowProbe && totalItems > COLLAPSED_PREVIEW_MAX_ITEMS
    // Record measured height during layout and commit snapshot state in onPlaced so measure
    // never mutates snapshot state directly while still detecting tall non-truncated cards.
    val pendingMeasuredHeight = remember { IntArray(1) { -1 } }
    val measureModifier = if (needsOverflowProbe) {
        Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val probeMaxHeight = (collapsedHeightPx + probeMarginPx).coerceAtLeast(0)
                val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = probeMaxHeight))
                pendingMeasuredHeight[0] = if (truncatedItems) collapsedHeightPx + 1 else placeable.height
                val visibleHeight = placeable.height.coerceAtMost(collapsedHeightPx)
                layout(placeable.width, visibleHeight) {
                    placeable.placeRelative(0, 0)
                }
            }
            .onPlaced {
                val reportedHeight = pendingMeasuredHeight[0]
                if (reportedHeight >= 0) {
                    pendingMeasuredHeight[0] = -1
                    state.onBodyHeightChanged(reportedHeight)
                }
            }
            .padding(vertical = MemoCardTokens.BodyVerticalPadding)
    } else {
        Modifier
            .fillMaxWidth()
            .padding(vertical = MemoCardTokens.BodyVerticalPadding)
    }
    MarkdownIrRenderer(
        document = state.renderDocument,
        presentationPlan = state.presentationPlan,
        maxVisibleBlocks = if (needsOverflowProbe) COLLAPSED_PREVIEW_MAX_ITEMS else Int.MAX_VALUE,
        presentationPolicy = MarkdownPresentationPolicy.MEMO_CARD,
        modifier = measureModifier,
        onTaskClick = state.onTodoClick,
        onImageClick = state.onImageClick,
        mediaPresentationResolver = state.mediaPresentationResolver,
        enableTextSelection = state.allowFreeTextCopy,
        textSelectionRegistrar = selectionRegistrar,
        onTextBodyClick = state.onBodyClick,
        onTextLongClick = state.onLongClick,
        mediaContent = state.mediaContent,
    )
}

@Composable
private fun BoxScope.MemoCardCollapsedOverlay() {
    Box(
        modifier =
        Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(MemoCardTokens.CollapsedBodyOverlayHeight)
            .background(
                brush =
                Brush.verticalGradient(
                    colors =
                    listOf(
                        Color.Transparent,
                        MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ),
            ),
    )
}
