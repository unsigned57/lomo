package com.lomo.ui.component.common

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal fun shouldShowDraggableScrollbar(canScroll: Boolean): Boolean = canScroll

@Stable
internal data class ScrollbarThumbMetrics(val thumbExtentPx: Float, val thumbOffsetPx: Float)

@Stable
internal data class LazyListScrollTarget(val index: Int, val scrollOffsetPx: Int)

internal fun resolveScrollbarThumbMetrics(
    trackExtentPx: Float,
    thumbExtentPx: Float,
    scrollFraction: Float,
): ScrollbarThumbMetrics {
    val safeTrackExtent = trackExtentPx.coerceAtLeast(0f)
    val resolvedThumbExtent = thumbExtentPx.coerceIn(0f, safeTrackExtent)
    val maxThumbOffset = (safeTrackExtent - resolvedThumbExtent).coerceAtLeast(0f)
    return ScrollbarThumbMetrics(
        thumbExtentPx = resolvedThumbExtent,
        thumbOffsetPx = maxThumbOffset * scrollFraction.coerceIn(0f, 1f),
    )
}

internal fun mapThumbFractionToScrollOffset(thumbFraction: Float, maxScrollOffset: Int): Int =
    (thumbFraction.coerceIn(0f, 1f) * maxScrollOffset.coerceAtLeast(0)).roundToInt()

internal fun mapDraggedThumbOffsetToFraction(
    draggedThumbOffsetPx: Float,
    trackExtentPx: Float,
    thumbExtentPx: Float,
): Float {
    val safeTrackExtent = trackExtentPx.coerceAtLeast(0f)
    val resolvedThumbExtent = thumbExtentPx.coerceIn(0f, safeTrackExtent)
    val draggableExtent = (safeTrackExtent - resolvedThumbExtent).coerceAtLeast(1f)
    return (draggedThumbOffsetPx / draggableExtent).coerceIn(0f, 1f)
}

/** Pins the thumb to the rail extremes when the list cannot scroll any further in that direction. */
internal fun resolveLazyListThumbFractionAtBoundaries(
    rawFraction: Float,
    canScrollBackward: Boolean,
    canScrollForward: Boolean,
): Float {
    val clamped = rawFraction.coerceIn(0f, 1f)
    return when {
        !canScrollForward -> 1f
        !canScrollBackward -> 0f
        else -> clamped
    }
}

@Composable
fun WithDraggableScrollbar(
    state: ScrollState,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!enabled) {
        Box(modifier = Modifier.then(modifier), content = content)
        return
    }
    Box(modifier = modifier) {
        content()
        ScrollStateScrollbar(state)
    }
}

// Keep scroll-position observation outside the composition scope that invokes list content.
@Composable
private fun BoxScope.ScrollStateScrollbar(state: ScrollState) {
    val thumbExtentPx = with(LocalDensity.current) { DraggableScrollbarTokens.ThumbHeight.toPx() }
    val dragScope = rememberCoroutineScope()
    val canScroll by remember(state) {
        derivedStateOf { state.maxValue > 0 && state.viewportSize > 0 }
    }
    val thumbFractionState =
        remember(state) {
            derivedStateOf {
                if (state.maxValue <= 0 || state.viewportSize <= 0) {
                    0f
                } else {
                    (state.value.toFloat() / state.maxValue.toFloat()).coerceIn(0f, 1f)
                }
            }
        }
    val scrollRequestDispatcher =
        remember(state) {
            ScrollRequestDispatcher<Int> { targetOffset ->
                CoroutineScrollRequest(
                    dragScope.launch {
                        state.scrollTo(targetOffset)
                    },
                )
            }
        }
    DisposableEffect(scrollRequestDispatcher) {
        onDispose { scrollRequestDispatcher.cancelActiveRequest() }
    }
    val interaction =
        rememberDraggableScrollbarInteractionState(
            canScroll = canScroll,
            isScrollInProgress = state.isScrollInProgress,
        )

    DraggableScrollbarOverlay(
        visible = shouldShowDraggableScrollbar(canScroll = canScroll),
        isThumbDragged = interaction.isThumbDragged,
        isScrollInProgress = state.isScrollInProgress,
        recentlyScrolled = interaction.recentlyScrolled,
        thumbFraction = { thumbFractionState.value },
        thumbExtentPx = thumbExtentPx,
        onThumbFractionChanged = { fraction ->
            scrollRequestDispatcher.dispatch(
                mapThumbFractionToScrollOffset(
                    thumbFraction = fraction,
                    maxScrollOffset = state.maxValue,
                ),
            )
        },
        onDragStateChanged = { dragging ->
            if (!dragging) {
                scrollRequestDispatcher.cancelActiveRequest()
            }
            interaction.isThumbDragged = dragging
        },
    )
}

@Composable
fun WithDraggableScrollbar(
    state: LazyListState,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    totalItemsCountOverride: Int? = null,
    scrollTargetItemsCountOverride: Int? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!enabled) {
        Box(modifier = Modifier.then(modifier), content = content)
        return
    }
    Box(modifier = modifier) {
        content()
        LazyListScrollbar(
            state = state,
            totalItemsCountOverride = totalItemsCountOverride,
            scrollTargetItemsCountOverride = scrollTargetItemsCountOverride,
        )
    }
}

private class LazyListScrollbarDragSession {
    var anchor: LazyListScrollbarDragAnchor? = null
    var lastFraction: Float? = null

    fun begin(anchor: LazyListScrollbarDragAnchor?) {
        this.anchor = anchor
        this.lastFraction = null
    }

    fun end() {
        anchor = null
        lastFraction = null
    }
}

@Composable
private fun BoxScope.LazyListScrollbar(
    state: LazyListState,
    totalItemsCountOverride: Int?,
    scrollTargetItemsCountOverride: Int?,
) {
    val thumbExtentPx = with(LocalDensity.current) { DraggableScrollbarTokens.ThumbHeight.toPx() }
    val estimator = remember { LazyListScrollbarEstimator() }
    val totalItemsOverrideState = rememberUpdatedState(totalItemsCountOverride)
    val scrollTargetItemsOverrideState = rememberUpdatedState(scrollTargetItemsCountOverride)
    val scrollFractionState =
        remember(state, estimator) {
            derivedStateOf {
                estimator.estimateScrollFraction(
                    layoutInfo = state.layoutInfo,
                    canScrollBackward = state.canScrollBackward,
                    canScrollForward = state.canScrollForward,
                    totalItemsCountOverride = totalItemsOverrideState.value,
                )
            }
        }
    val canScroll by remember(scrollFractionState) { derivedStateOf { scrollFractionState.value != null } }
    val computeMetrics = {
        estimator.update(
            snapshot =
            state.layoutInfo.toLazyListScrollbarSnapshot(
                canScrollBackward = state.canScrollBackward,
                canScrollForward = state.canScrollForward,
            ),
            totalItemsCountOverride = totalItemsOverrideState.value,
            scrollTargetItemsCountOverride = scrollTargetItemsOverrideState.value,
        )
    }
    val dragSession = remember(state) { LazyListScrollbarDragSession() }
    val interaction =
        rememberDraggableScrollbarInteractionState(
            canScroll = canScroll,
            isScrollInProgress = state.isScrollInProgress,
        )

    // While holding a drag at the materialized Paging boundary, advance the list as new pages load.
    LaunchedEffect(state, scrollTargetItemsCountOverride, interaction.isThumbDragged) {
        if (!interaction.isThumbDragged) return@LaunchedEffect
        val anchor = dragSession.anchor ?: return@LaunchedEffect
        val heldFraction = dragSession.lastFraction ?: return@LaunchedEffect
        val metrics = computeMetrics() ?: return@LaunchedEffect
        val target =
            anchor.targetForFraction(
                fraction = heldFraction,
                scrollTargetItemsCount = metrics.scrollTargetItemsCount,
                currentMetrics = metrics,
            )
        state.requestScrollToItem(target.index, target.scrollOffsetPx)
    }

    DraggableScrollbarOverlay(
        visible = shouldShowDraggableScrollbar(canScroll = canScroll),
        isThumbDragged = interaction.isThumbDragged,
        isScrollInProgress = state.isScrollInProgress,
        recentlyScrolled = interaction.recentlyScrolled,
        thumbFraction = { scrollFractionState.value ?: 0f },
        thumbExtentPx = thumbExtentPx,
        onThumbFractionChanged = { fraction ->
            val metrics = computeMetrics() ?: return@DraggableScrollbarOverlay
            val anchor = dragSession.anchor ?: metrics.createDragAnchor().also { dragSession.anchor = it }
            dragSession.lastFraction = fraction
            val target =
                anchor.targetForFraction(
                    fraction = fraction,
                    scrollTargetItemsCount = metrics.scrollTargetItemsCount,
                    currentMetrics = metrics,
                )
            state.requestScrollToItem(target.index, target.scrollOffsetPx)
        },
        onDragStateChanged = { dragging ->
            if (dragging) {
                dragSession.begin(computeMetrics()?.createDragAnchor())
            } else {
                dragSession.end()
            }
            interaction.isThumbDragged = dragging
        },
    )
}
