package com.lomo.ui.component.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.AppHapticFeedback
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs
import kotlin.math.roundToInt

private const val THUMB_OFFSET_SETTLE_EPSILON_PX = 0.5f

private data class ThumbOffsetCommand(val targetPx: Float, val snap: Boolean)

@Composable
internal fun rememberScrollbarThumbOffset(
    targetOffsetPx: () -> Float,
    animationSpec: AnimationSpec<Float>,
    snapToTarget: () -> Boolean = { false },
): State<Float> {
    // Seed a restored position immediately; only the effect subscribes to subsequent targets.
    val animation = remember { Animatable(Snapshot.withoutReadObservation(targetOffsetPx)) }
    val currentTarget by rememberUpdatedState(targetOffsetPx)
    val currentSnap by rememberUpdatedState(snapToTarget)
    LaunchedEffect(animation, animationSpec) {
        snapshotFlow {
            ThumbOffsetCommand(
                targetPx = currentTarget(),
                snap = currentSnap(),
            )
        }.collectLatest { command ->
            if (command.snap || abs(animation.value - command.targetPx) <= THUMB_OFFSET_SETTLE_EPSILON_PX) {
                animation.snapTo(command.targetPx)
            } else {
                animation.animateTo(command.targetPx, animationSpec)
            }
        }
    }
    return animation.asState()
}

@Composable
internal fun rememberDraggableScrollbarInteractionState(
    canScroll: Boolean,
    isScrollInProgress: Boolean,
): DraggableScrollbarInteractionState {
    val state = remember { DraggableScrollbarInteractionState() }
    LaunchedEffect(canScroll, isScrollInProgress, state.isThumbDragged) {
        if (!canScroll) {
            state.recentlyScrolled = false
            return@LaunchedEffect
        }
        if (isScrollInProgress || state.isThumbDragged) {
            state.recentlyScrolled = true
            return@LaunchedEffect
        }
        if (state.recentlyScrolled) {
            delay(DraggableScrollbarTokens.FadeOutDelayMillis)
            state.recentlyScrolled = false
        }
    }
    return state
}

@Stable
internal class DraggableScrollbarInteractionState {
    var isThumbDragged by mutableStateOf(false)
    var recentlyScrolled by mutableStateOf(false)
}

@Composable
internal fun BoxScope.DraggableScrollbarOverlay(
    visible: Boolean,
    isThumbDragged: Boolean,
    isScrollInProgress: Boolean,
    recentlyScrolled: Boolean,
    thumbFraction: () -> Float,
    thumbExtentPx: Float,
    onThumbFractionChanged: (Float) -> Unit,
    onDragStateChanged: (Boolean) -> Unit,
) {
    val lomoMotion = LocalLomoMotion.current
    val componentMotion = lomoMotion.component
    val layoutMotion = lomoMotion.layout
    var trackHeightPx by remember { mutableFloatStateOf(0f) }
    var draggedThumbOffsetPx by remember { mutableFloatStateOf(0f) }
    var trackCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val visualState =
        resolveScrollbarThumbVisualState(
            isThumbDragged = isThumbDragged,
            isScrollInProgress = isScrollInProgress,
            recentlyScrolled = recentlyScrolled,
        )
    val thumbWidthState = rememberAnimatedThumbWidth(isThumbDragged = isThumbDragged)
    val thumbAlphaState = rememberDraggableScrollbarThumbAlpha(visualState = visualState)
    val thumbColor = MaterialTheme.colorScheme.onSurface
    val haptics = LocalAppHapticFeedback.current
    val lastSettledOffsetHolder = remember { FloatArray(1) }
    val snapNextIdleSettlement = remember { booleanArrayOf(false) }

    AnimatedVisibility(
        visible = visible,
        modifier =
        Modifier
            .align(Alignment.CenterEnd)
            .padding(
                top = DraggableScrollbarTokens.TrackPadding,
                bottom = DraggableScrollbarTokens.TrackPadding,
                end = DraggableScrollbarTokens.EndPadding,
            ),
        enter = draggableScrollbarFadeInTransition(componentMotion),
        exit = draggableScrollbarFadeOutTransition(componentMotion),
    ) {
        val resolvedThumbExtentPx = thumbExtentPx.coerceIn(0f, trackHeightPx)
        val displayedThumbOffsetPx = rememberDraggableScrollbarDisplayedOffset(
            trackHeightPx = trackHeightPx,
            thumbExtentPx = thumbExtentPx,
            isThumbDragged = isThumbDragged,
            isScrollInProgress = isScrollInProgress,
            draggedThumbOffsetPx = draggedThumbOffsetPx,
            thumbFraction = thumbFraction,
            lastSettledOffsetHolder = lastSettledOffsetHolder,
            snapNextIdleSettlement = snapNextIdleSettlement,
            animationSpec = layoutMotion.fastSpatialSpec(),
        )
        Box(
            modifier =
            Modifier.draggableScrollbarTrackModifier(
                onTrackHeightChanged = { trackHeightPx = it },
                onTrackCoordinatesChanged = { trackCoordinates = it },
            ),
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                if (size.height <= 0f || size.width <= 0f) {
                    return@Canvas
                }
                val thumbWidthPx = thumbWidthState.value.toPx()
                val cornerPx = thumbWidthPx / 2f
                drawRoundRect(
                    color = thumbColor.copy(alpha = thumbAlphaState.value),
                    topLeft = Offset(size.width - thumbWidthPx, displayedThumbOffsetPx()),
                    size = Size(thumbWidthPx, resolvedThumbExtentPx.coerceAtMost(size.height)),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                )
            }
            if (trackHeightPx > 0f && resolvedThumbExtentPx > 0f) {
                Box(
                    modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .draggableScrollbarThumbDragModifier(
                            thumbOffsetPx = displayedThumbOffsetPx,
                            trackCoordinates = { trackCoordinates },
                            trackHeightPx = trackHeightPx,
                            thumbExtentPx = resolvedThumbExtentPx,
                            onDraggedThumbOffsetChanged = { draggedThumbOffsetPx = it },
                            onThumbFractionChanged = onThumbFractionChanged,
                            onDragStateChanged = onDragStateChanged,
                            haptics = haptics,
                        ),
                )
            }
        }
    }
}

@Composable
private fun rememberDraggableScrollbarDisplayedOffset(
    trackHeightPx: Float,
    thumbExtentPx: Float,
    isThumbDragged: Boolean,
    isScrollInProgress: Boolean,
    draggedThumbOffsetPx: Float,
    thumbFraction: () -> Float,
    lastSettledOffsetHolder: FloatArray,
    snapNextIdleSettlement: BooleanArray,
    animationSpec: AnimationSpec<Float>,
): () -> Float {
    val directOffsetPx = {
        resolveScrollbarThumbMetrics(
            trackExtentPx = trackHeightPx,
            thumbExtentPx = thumbExtentPx,
            scrollFraction = thumbFraction(),
        ).thumbOffsetPx
    }
    // During free scrolling, avoid emitting per-pixel commands into Animatable.snapTo
    // (which contends on MutatorMutex); directOffsetPx drives draw/layout directly and the
    // first idle tick after scrolling snaps straight to directOffsetPx instead of springing
    // back from the stale pre-scroll position.
    val settledOffsetPx by rememberScrollbarThumbOffset(
        targetOffsetPx = {
            when {
                isThumbDragged -> {
                    snapNextIdleSettlement[0] = true
                    draggedThumbOffsetPx.also { lastSettledOffsetHolder[0] = it }
                }

                isScrollInProgress -> {
                    snapNextIdleSettlement[0] = true
                    lastSettledOffsetHolder[0]
                }

                else -> directOffsetPx().also { lastSettledOffsetHolder[0] = it }
            }
        },
        animationSpec = animationSpec,
        snapToTarget = {
            when {
                isThumbDragged || isScrollInProgress -> true

                snapNextIdleSettlement[0] -> {
                    snapNextIdleSettlement[0] = false
                    true
                }

                else -> false
            }
        },
    )
    return {
        resolveDisplayedThumbOffsetPx(
            isThumbDragged = isThumbDragged,
            isScrollInProgress = isScrollInProgress || snapNextIdleSettlement[0],
            draggedThumbOffsetPx = draggedThumbOffsetPx,
            directThumbOffsetPx = directOffsetPx(),
            settledThumbOffsetPx = settledOffsetPx,
        )
    }
}

private fun Modifier.draggableScrollbarTrackModifier(
    onTrackHeightChanged: (Float) -> Unit,
    onTrackCoordinatesChanged: (LayoutCoordinates) -> Unit,
): Modifier = this
    .fillMaxHeight()
    .width(DraggableScrollbarTokens.TouchTargetWidth)
    .onGloballyPositioned(onTrackCoordinatesChanged)
    .onSizeChanged { size -> onTrackHeightChanged(size.height.toFloat()) }

@Composable
private fun Modifier.draggableScrollbarThumbDragModifier(
    thumbOffsetPx: () -> Float,
    trackCoordinates: () -> LayoutCoordinates?,
    trackHeightPx: Float,
    thumbExtentPx: Float,
    onDraggedThumbOffsetChanged: (Float) -> Unit,
    onThumbFractionChanged: (Float) -> Unit,
    onDragStateChanged: (Boolean) -> Unit,
    haptics: AppHapticFeedback,
): Modifier {
    val thumbHeight = with(LocalDensity.current) { thumbExtentPx.toDp() }
    var thumbCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val thumbOffsetRef = rememberUpdatedState(thumbOffsetPx)
    val trackCoordsRef = rememberUpdatedState(trackCoordinates)
    val thumbCoordsRef = rememberUpdatedState(thumbCoordinates)
    val trackHeightRef = rememberUpdatedState(trackHeightPx)
    val thumbExtentRef = rememberUpdatedState(thumbExtentPx)
    val onDraggedThumbOffsetChangedRef = rememberUpdatedState(onDraggedThumbOffsetChanged)
    val onThumbFractionChangedRef = rememberUpdatedState(onThumbFractionChanged)
    val onDragStateChangedRef = rememberUpdatedState(onDragStateChanged)
    val hapticsRef = rememberUpdatedState(haptics)
    return this
        .offset { IntOffset(x = 0, y = thumbOffsetRef.value().roundToInt()) }
        .width(DraggableScrollbarTokens.TouchTargetWidth)
        .height(thumbHeight)
        .onGloballyPositioned { thumbCoordinates = it }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                val trackPx = trackHeightRef.value
                val thumbPx = thumbExtentRef.value
                if (trackPx <= 0f) return@awaitEachGesture
                val initialThumbOffset = thumbOffsetRef.value()
                val pressTrackY =
                    resolveTrackLocalY(
                        trackCoordinates = trackCoordsRef.value(),
                        thumbCoordinates = thumbCoordsRef.value,
                        localPosition = down.position,
                        fallbackThumbOffsetPx = initialThumbOffset,
                    )
                var currentOffset =
                    resolveThumbDragStartOffsetFromPress(
                        pressY = pressTrackY,
                        currentThumbOffsetPx = initialThumbOffset,
                        thumbExtentPx = thumbPx,
                        trackHeightPx = trackPx,
                    ) ?: return@awaitEachGesture
                val grabOffsetInThumb = (pressTrackY - currentOffset).coerceIn(0f, thumbPx)
                down.consume()
                hapticsRef.value.longPress()
                onDraggedThumbOffsetChangedRef.value(currentOffset)
                onDragStateChangedRef.value(true)
                try {
                    var keepDragging = true
                    while (keepDragging) {
                        val event = awaitPointerEvent()
                        val change: PointerInputChange? =
                            event.changes.firstOrNull { it.id == down.id }
                        if (change == null || !change.pressed) {
                            keepDragging = false
                        } else {
                            val activeTrack = trackHeightRef.value
                            val activeThumb = thumbExtentRef.value
                            val pointerTrackY =
                                resolveTrackLocalY(
                                    trackCoordinates = trackCoordsRef.value(),
                                    thumbCoordinates = thumbCoordsRef.value,
                                    localPosition = change.position,
                                    fallbackThumbOffsetPx = currentOffset,
                                )
                            val nextOffset =
                                resolveThumbDragOffsetFromTrackPointer(
                                    pointerTrackY = pointerTrackY,
                                    grabOffsetInThumbPx = grabOffsetInThumb,
                                    trackHeightPx = activeTrack,
                                    thumbExtentPx = activeThumb,
                                )
                            if (nextOffset != currentOffset) {
                                currentOffset = nextOffset
                                onDraggedThumbOffsetChangedRef.value(currentOffset)
                                onThumbFractionChangedRef.value(
                                    mapDraggedThumbOffsetToFraction(
                                        draggedThumbOffsetPx = currentOffset,
                                        trackExtentPx = activeTrack,
                                        thumbExtentPx = activeThumb,
                                    ),
                                )
                            }
                        }
                        change?.consume()
                    }
                } finally {
                    onDragStateChangedRef.value(false)
                }
            }
        }
}

private fun resolveTrackLocalY(
    trackCoordinates: LayoutCoordinates?,
    thumbCoordinates: LayoutCoordinates?,
    localPosition: Offset,
    fallbackThumbOffsetPx: Float,
): Float = if (trackCoordinates?.isAttached == true && thumbCoordinates?.isAttached == true) {
    trackCoordinates.localPositionOf(thumbCoordinates, localPosition).y
} else {
    fallbackThumbOffsetPx + localPosition.y
}

@Composable
private fun rememberAnimatedThumbWidth(isThumbDragged: Boolean): State<Dp> {
    val motionScheme = LocalLomoMotion.current.component
    return animateDpAsState(
        targetValue = if (isThumbDragged) DraggableScrollbarTokens.DragWidth else DraggableScrollbarTokens.IdleWidth,
        animationSpec = motionScheme.defaultSpatialSpec(),
        label = "ScrollbarThumbWidth",
    )
}

@Composable
private fun rememberDraggableScrollbarThumbAlpha(visualState: ScrollbarThumbVisualState): State<Float> {
    val motionScheme = LocalLomoMotion.current.component
    return animateFloatAsState(
        targetValue = resolveScrollbarThumbAlpha(visualState),
        animationSpec = motionScheme.defaultEffectsSpec(),
        label = "ScrollbarThumbAlpha",
    )
}

private fun draggableScrollbarFadeInTransition(motionScheme: MotionScheme) = fadeIn(
    animationSpec =
    motionScheme.defaultEffectsSpec(),
)

private fun draggableScrollbarFadeOutTransition(motionScheme: MotionScheme) = fadeOut(
    animationSpec =
    motionScheme.defaultEffectsSpec(),
)
