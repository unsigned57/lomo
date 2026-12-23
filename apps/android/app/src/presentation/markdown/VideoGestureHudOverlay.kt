package com.lomo.app.presentation.markdown

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lomo.app.R
import com.lomo.ui.component.media.MediaPlayerIcons
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import kotlinx.coroutines.delay

private const val SEEK_BADGE_TIMEOUT_MS = 700L
private const val MUTED_VOLUME_THRESHOLD = 0.01f

@Composable
internal fun BoxScope.VideoGestureHudOverlay(hudState: VideoGestureHudState) {
    LaunchedEffect(hudState.kind, hudState.pulseToken) {
        if (hudState.kind == VideoGestureHudKind.SEEK_BACKWARD ||
            hudState.kind == VideoGestureHudKind.SEEK_FORWARD
        ) {
            delay(SEEK_BADGE_TIMEOUT_MS)
            if (hudState.kind == VideoGestureHudKind.SEEK_BACKWARD ||
                hudState.kind == VideoGestureHudKind.SEEK_FORWARD
            ) {
                hudState.clear()
            }
        }
    }

    AnimatedVisibility(
        visible = hudState.kind == VideoGestureHudKind.FAST_FORWARD,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 64.dp),
    ) {
        Surface(shape = AppShapes.Full, color = VideoControlColor) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = MediaPlayerIcons.FastForward,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(R.string.memo_video_speed_fast_forward),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }
        }
    }

    val centerVisible = hudState.kind != VideoGestureHudKind.NONE &&
        hudState.kind != VideoGestureHudKind.FAST_FORWARD
    AnimatedVisibility(
        visible = centerVisible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.align(Alignment.Center),
    ) {
        Surface(shape = AppShapes.Large, color = VideoControlColor) {
            VideoGestureCenterHudContent(hudState = hudState)
        }
    }
}

@Composable
private fun VideoGestureCenterHudContent(hudState: VideoGestureHudState) {
    Column(
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AppSpacing.Small),
    ) {
        when (hudState.kind) {
            VideoGestureHudKind.BRIGHTNESS -> {
                LomoIcon(
                    icon = LomoIcons.Brightness6,
                    contentDescription = stringResource(R.string.memo_video_brightness),
                    tint = Color.White,
                    modifier = Modifier.size(26.dp),
                )
                LinearProgressIndicator(
                    progress = { hudState.levelFraction },
                    modifier = Modifier.width(120.dp),
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.25f),
                )
            }

            VideoGestureHudKind.VOLUME -> {
                Icon(
                    imageVector = if (hudState.levelFraction <= MUTED_VOLUME_THRESHOLD) {
                        MediaPlayerIcons.VolumeOff
                    } else {
                        MediaPlayerIcons.VolumeUp
                    },
                    contentDescription = stringResource(R.string.memo_video_volume),
                    tint = Color.White,
                    modifier = Modifier.size(26.dp),
                )
                LinearProgressIndicator(
                    progress = { hudState.levelFraction },
                    modifier = Modifier.width(120.dp),
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.25f),
                )
            }

            VideoGestureHudKind.SCRUB -> {
                Text(
                    text = "${formatVideoTime(hudState.scrubTargetMs)} / ${formatVideoTime(hudState.scrubDurationMs)}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }

            VideoGestureHudKind.SEEK_BACKWARD -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = MediaPlayerIcons.Replay10,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = stringResource(R.string.memo_video_seek_backward_badge),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                }
            }

            VideoGestureHudKind.SEEK_FORWARD -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = MediaPlayerIcons.Forward10,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = stringResource(R.string.memo_video_seek_forward_badge),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                }
            }

            VideoGestureHudKind.NONE, VideoGestureHudKind.FAST_FORWARD -> Unit
        }
    }
}
