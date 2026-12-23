package com.lomo.ui.component.common

internal fun resolveScrollbarThumbVisualState(
    isThumbDragged: Boolean,
    isScrollInProgress: Boolean,
    recentlyScrolled: Boolean,
): ScrollbarThumbVisualState = when {
    isThumbDragged -> ScrollbarThumbVisualState.Drag
    isScrollInProgress || recentlyScrolled -> ScrollbarThumbVisualState.Active
    else -> ScrollbarThumbVisualState.Idle
}

internal fun resolveScrollbarThumbAlpha(state: ScrollbarThumbVisualState): Float = when (state) {
    ScrollbarThumbVisualState.Idle -> DraggableScrollbarTokens.IdleAlpha
    ScrollbarThumbVisualState.Active -> DraggableScrollbarTokens.ActiveAlpha
    ScrollbarThumbVisualState.Drag -> DraggableScrollbarTokens.DragAlpha
}

internal fun resolveDisplayedThumbOffsetPx(
    isThumbDragged: Boolean,
    isScrollInProgress: Boolean,
    draggedThumbOffsetPx: Float,
    directThumbOffsetPx: Float,
    settledThumbOffsetPx: Float,
): Float = when {
    isThumbDragged -> draggedThumbOffsetPx
    isScrollInProgress -> directThumbOffsetPx
    else -> settledThumbOffsetPx
}

internal fun resolveThumbDragStartOffsetFromPress(
    pressY: Float,
    currentThumbOffsetPx: Float,
    thumbExtentPx: Float,
    trackHeightPx: Float,
): Float? {
    if (trackHeightPx <= 0f || thumbExtentPx <= 0f) return null
    val resolvedThumbExtent = thumbExtentPx.coerceIn(0f, trackHeightPx)
    val maxOffset = (trackHeightPx - resolvedThumbExtent).coerceAtLeast(0f)
    val thumbTop = currentThumbOffsetPx.coerceIn(0f, maxOffset)
    val thumbBottom = thumbTop + resolvedThumbExtent
    if (pressY in thumbTop..thumbBottom) {
        return thumbTop
    }
    return null
}

internal fun resolveThumbDragOffsetFromTrackPointer(
    pointerTrackY: Float,
    grabOffsetInThumbPx: Float,
    trackHeightPx: Float,
    thumbExtentPx: Float,
): Float {
    val safeTrackHeight = trackHeightPx.coerceAtLeast(0f)
    val resolvedThumbExtent = thumbExtentPx.coerceIn(0f, safeTrackHeight)
    val maxOffset = (safeTrackHeight - resolvedThumbExtent).coerceAtLeast(0f)
    return (pointerTrackY - grabOffsetInThumbPx).coerceIn(0f, maxOffset)
}
