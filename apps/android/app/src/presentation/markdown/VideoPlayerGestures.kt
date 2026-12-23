package com.lomo.app.presentation.markdown

import android.app.Activity
import android.media.AudioManager
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.IntSize
import androidx.media3.common.Player
import kotlin.math.abs

private const val EDGE_GUARD_DP = 24f
private const val DOUBLE_TAP_LEFT_BOUND = 0.35f
private const val DOUBLE_TAP_RIGHT_BOUND = 0.65f
private const val LONG_PRESS_SPEED = 2.0f
private const val HORIZONTAL_SCRUB_SPAN_MS = 90_000L
private const val MIN_BRIGHTNESS = 0.01f
private const val DEFAULT_BRIGHTNESS = 0.5f
private const val VERTICAL_DRAG_SCALE = 0.65f
private const val MIN_PINCH_DELTA = 0.005f
private const val MAX_PINCH_ZOOM = 3.0f
private const val MIN_PINCH_ZOOM = 1.0f

internal enum class VideoGestureHudKind {
    NONE,
    BRIGHTNESS,
    VOLUME,
    SCRUB,
    SEEK_BACKWARD,
    SEEK_FORWARD,
    FAST_FORWARD,
}

@Stable
internal class VideoGestureHudState {
    var kind by mutableStateOf(VideoGestureHudKind.NONE)
    var levelFraction by mutableFloatStateOf(0f)
    var scrubTargetMs by mutableLongStateOf(0L)
    var scrubDurationMs by mutableLongStateOf(0L)
    var zoomScale by mutableFloatStateOf(1f)
    var pulseToken by mutableLongStateOf(0L)

    fun pulse(nextKind: VideoGestureHudKind) {
        kind = nextKind
        pulseToken += 1L
    }

    fun clear() {
        kind = VideoGestureHudKind.NONE
    }
}

internal data class VideoGestureCallbacks(
    val onSingleTap: () -> Unit,
    val onDoubleTapCenter: () -> Unit,
    val onSeekBackward: () -> Unit,
    val onSeekForward: () -> Unit,
    val onTemporarySpeed: (Float?) -> Unit,
    val onScrubCommit: (Long) -> Unit,
)

internal fun Modifier.videoPlayerGestures(
    player: Player?,
    enabled: Boolean,
    fullscreen: Boolean,
    hudState: VideoGestureHudState,
    activity: Activity?,
    audioManager: AudioManager?,
    callbacks: VideoGestureCallbacks,
): Modifier {
    val interactive = enabled && player != null
    val taps = videoTapGestures(interactive, hudState, callbacks)
    if (!fullscreen || !enabled || player == null) return taps
    if (activity == null || audioManager == null) return taps
    return taps.videoDragAndPinchGestures(player, hudState, activity, audioManager, callbacks)
}

private fun Modifier.videoTapGestures(
    enabled: Boolean,
    hudState: VideoGestureHudState,
    callbacks: VideoGestureCallbacks,
): Modifier = pointerInput(enabled, callbacks) {
    detectTapGestures(
        onTap = { callbacks.onSingleTap() },
        onDoubleTap = { offset ->
            if (!enabled) return@detectTapGestures
            val ratio = offset.x / size.width.toFloat().coerceAtLeast(1f)
            when {
                ratio < DOUBLE_TAP_LEFT_BOUND -> {
                    hudState.pulse(VideoGestureHudKind.SEEK_BACKWARD)
                    callbacks.onSeekBackward()
                }

                ratio > DOUBLE_TAP_RIGHT_BOUND -> {
                    hudState.pulse(VideoGestureHudKind.SEEK_FORWARD)
                    callbacks.onSeekForward()
                }

                else -> callbacks.onDoubleTapCenter()
            }
        },
        onLongPress = {
            if (!enabled) return@detectTapGestures
            hudState.kind = VideoGestureHudKind.FAST_FORWARD
            callbacks.onTemporarySpeed(LONG_PRESS_SPEED)
        },
        onPress = {
            try {
                tryAwaitRelease()
            } finally {
                if (hudState.kind == VideoGestureHudKind.FAST_FORWARD) {
                    callbacks.onTemporarySpeed(null)
                    hudState.clear()
                }
            }
        },
    )
}

private fun Modifier.videoDragAndPinchGestures(
    player: Player,
    hudState: VideoGestureHudState,
    activity: Activity,
    audioManager: AudioManager,
    callbacks: VideoGestureCallbacks,
): Modifier = pointerInput(player, activity, callbacks) {
    val edgeGuardPx = EDGE_GUARD_DP * density
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.position.x < edgeGuardPx || down.position.x > size.width - edgeGuardPx) {
            return@awaitEachGesture
        }
        val session = DragGestureSession(down, viewConfiguration.touchSlop, size, player, activity, audioManager)
        trackDragGestureLoop(
            session = session,
            hudState = hudState,
            callbacks = callbacks,
        )
    }
}

private class DragGestureSession(
    val down: PointerInputChange,
    val touchSlop: Float,
    size: IntSize,
    player: Player,
    val activity: Activity,
    val audio: AudioManager,
) {
    val width = size.width.toFloat().coerceAtLeast(1f)
    val height = size.height.toFloat().coerceAtLeast(1f)
    val startPositionMs = player.currentPosition
    val durationMs = player.duration
    val startBrightness = readWindowBrightness(activity)
    val startVolumeFraction = readMediaVolumeFraction(audio)
    var mode: DragMode = DragMode.UNDECIDED
    var totalDx: Float = 0f
    var totalDy: Float = 0f
}

private suspend fun AwaitPointerEventScope.trackDragGestureLoop(
    session: DragGestureSession,
    hudState: VideoGestureHudState,
    callbacks: VideoGestureCallbacks,
) {
    var active = true
    while (active) {
        val event = awaitPointerEvent()
        val pressed = event.changes.filter { it.pressed }
        if (pressed.isEmpty()) {
            active = false
        } else if (pressed.size >= 2) {
            val zoom = event.calculateZoom()
            if (abs(zoom - 1f) > MIN_PINCH_DELTA) {
                session.mode = DragMode.PINCH
                hudState.zoomScale = (hudState.zoomScale * zoom).coerceIn(MIN_PINCH_ZOOM, MAX_PINCH_ZOOM)
                pressed.forEach { it.consume() }
            }
        } else if (session.mode != DragMode.PINCH) {
            val change = pressed.first()
            val delta = change.positionChange()
            session.totalDx += delta.x
            session.totalDy += delta.y
            if (session.mode == DragMode.UNDECIDED) {
                resolveDragMode(session, hudState)
            }
            applyDragStep(session, change, hudState)
        }
    }

    if (session.mode == DragMode.HORIZONTAL_SCRUB) {
        callbacks.onScrubCommit(hudState.scrubTargetMs)
    }
    if (session.mode != DragMode.UNDECIDED && session.mode != DragMode.PINCH) {
        hudState.clear()
    }
}

private fun resolveDragMode(session: DragGestureSession, hudState: VideoGestureHudState) {
    if (abs(session.totalDx) > session.touchSlop && abs(session.totalDx) > abs(session.totalDy)) {
        if (session.durationMs > 0L) {
            session.mode = DragMode.HORIZONTAL_SCRUB
            hudState.scrubDurationMs = session.durationMs
            hudState.scrubTargetMs = session.startPositionMs
            hudState.kind = VideoGestureHudKind.SCRUB
        }
    } else if (abs(session.totalDy) > session.touchSlop && abs(session.totalDy) > abs(session.totalDx)) {
        session.mode = if (session.down.position.x < session.width / 2f) {
            DragMode.BRIGHTNESS
        } else {
            DragMode.VOLUME
        }
    }
}

private fun applyDragStep(session: DragGestureSession, change: PointerInputChange, hudState: VideoGestureHudState) {
    when (session.mode) {
        DragMode.HORIZONTAL_SCRUB -> {
            change.consume()
            val spanMs = minOf(session.durationMs, HORIZONTAL_SCRUB_SPAN_MS)
            val target = (session.startPositionMs + (session.totalDx / session.width * spanMs).toLong())
                .coerceIn(0L, session.durationMs)
            hudState.scrubTargetMs = target
            hudState.scrubDurationMs = session.durationMs
        }

        DragMode.BRIGHTNESS -> {
            change.consume()
            val verticalSpan = (session.height * VERTICAL_DRAG_SCALE).coerceAtLeast(1f)
            val next = (session.startBrightness - session.totalDy / verticalSpan).coerceIn(MIN_BRIGHTNESS, 1f)
            applyWindowBrightness(session.activity, next)
            hudState.kind = VideoGestureHudKind.BRIGHTNESS
            hudState.levelFraction = next
        }

        DragMode.VOLUME -> {
            change.consume()
            val verticalSpan = (session.height * VERTICAL_DRAG_SCALE).coerceAtLeast(1f)
            val next = (session.startVolumeFraction - session.totalDy / verticalSpan).coerceIn(0f, 1f)
            applyMediaVolumeFraction(session.audio, next)
            hudState.kind = VideoGestureHudKind.VOLUME
            hudState.levelFraction = next
        }

        DragMode.UNDECIDED, DragMode.PINCH -> Unit
    }
}

private enum class DragMode {
    UNDECIDED,
    HORIZONTAL_SCRUB,
    BRIGHTNESS,
    VOLUME,
    PINCH,
}

private fun readMediaVolumeFraction(manager: AudioManager): Float {
    val maxVolume = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    return manager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume
}

private fun applyMediaVolumeFraction(manager: AudioManager, fraction: Float) {
    val maxVolume = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    manager.setStreamVolume(
        AudioManager.STREAM_MUSIC,
        (fraction * maxVolume).toInt().coerceIn(0, maxVolume),
        0,
    )
}

private fun readWindowBrightness(activity: Activity): Float {
    val current = activity.window.attributes.screenBrightness
    return if (current in 0f..1f) current else DEFAULT_BRIGHTNESS
}

private fun applyWindowBrightness(activity: Activity, brightness: Float) {
    val window = activity.window
    val attributes = window.attributes
    attributes.screenBrightness = brightness.coerceIn(MIN_BRIGHTNESS, 1f)
    window.attributes = attributes
}
