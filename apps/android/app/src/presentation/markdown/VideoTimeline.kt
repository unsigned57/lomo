package com.lomo.app.presentation.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.state.rememberProgressStateWithTickInterval
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.app.media.ActiveVideo
import com.lomo.app.media.VideoPlaybackState
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.media.MediaPlayerIcons
import com.lomo.ui.theme.AppShapes
import java.util.Locale
import kotlin.math.roundToLong

private const val MILLIS_PER_SECOND = 1000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L
private const val PROGRESS_TICK_MS = 200L

internal fun formatVideoTime(millis: Long): String {
    val totalSeconds = millis.coerceAtLeast(0L) / MILLIS_PER_SECOND
    val hours = totalSeconds / SECONDS_PER_HOUR
    val minutes = (totalSeconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
    val seconds = totalSeconds % SECONDS_PER_MINUTE
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}

@Composable
internal fun VideoTransportBar(
    video: ActiveVideo,
    state: VideoPlaybackState,
    controls: VideoControls,
    inline: Boolean,
    narrow: Boolean,
    showMute: Boolean,
    modifier: Modifier = Modifier,
) {
    val session = controls.session
    val player = session.player
    Row(
        modifier = modifier.fillMaxWidth().videoPill()
            .height(if (inline) 44.dp else 52.dp)
            .padding(start = if (narrow) 0.dp else 12.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (narrow) {
            LomoIconButton(onClick = session::togglePlayPause) {
                VideoPlayIcon(video.showPause)
            }
        }
        if (player != null) {
            VideoTimeline(player, controls, inline)
        } else {
            Text(
                stringResource(R.string.memo_video_opening),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
            )
        }
        if (showMute) MuteButton(session, state.isMuted)
        if (video.fullscreen) {
            LomoIconButton(onClick = {
                controls.landscape = !(controls.landscape ?: (video.width >= video.height))
            }) {
                Icon(
                    MediaPlayerIcons.ScreenRotation,
                    stringResource(R.string.memo_video_rotate),
                    tint = Color.White,
                )
            }
        }
        FullscreenButton(session, video.fullscreen)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RowScope.VideoTimeline(player: Player, controls: VideoControls, inline: Boolean) {
    val session = controls.session
    val progress = rememberProgressStateWithTickInterval(player, PROGRESS_TICK_MS)
    val duration = progress.durationMs
    var scrub by remember(player) { mutableStateOf<Float?>(null) }
    DisposableEffect(player) {
        onDispose { controls.dragging = false }
    }
    val seekable = duration > 0 && player.isCurrentMediaItemSeekable
    val fraction = scrub ?: if (duration > 0) (progress.currentPositionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val position = scrub?.let { (it * duration).roundToLong() } ?: progress.currentPositionMs
    val slider = rememberSliderState(value = fraction, trackRange = 0f..1f)
    LaunchedEffect(fraction) {
        if (slider.value != fraction) slider.value = fraction
    }
    val description = stringResource(R.string.memo_video_position)
    val colors = SliderDefaults.colors(
        thumbColor = Color.White,
        activeTrackColor = Color.White,
        inactiveTrackColor = Color.White.copy(alpha = 0.32f),
    )
    var barWidthPx by remember { mutableIntStateOf(0) }
    val showDurationThresholdPx = with(LocalDensity.current) { 146.dp.toPx() }
    Box(
        Modifier
            .weight(1f)
            .onSizeChanged { barWidthPx = it.width },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VideoTime(position, Modifier.benchmarkAnchor(BenchmarkAnchorContract.VIDEO_ELAPSED))
            Slider(
                state = slider,
                enabled = seekable,
                onValueChange = {
                    controls.dragging = true
                    scrub = it
                },
                onValueChangeFinished = {
                    scrub?.let { session.seek((it * duration).roundToLong()) }
                    scrub = null
                    controls.dragging = false
                },
                modifier = Modifier.weight(1f).semantics { contentDescription = description },
                colors = colors,
                thumb = {
                    Box(Modifier.size(4.dp, if (inline) 22.dp else 40.dp).background(Color.White, AppShapes.Full))
                },
                track = {
                    SliderDefaults.Track(
                        sliderState = it,
                        modifier = Modifier.height(if (inline) 6.dp else 16.dp),
                        colors = colors,
                        drawStopIndicator = null,
                    )
                },
            )
            if (duration > 0 && barWidthPx >= showDurationThresholdPx) {
                VideoTime(duration)
            }
        }
    }
}

@Composable
private fun VideoTime(millis: Long, modifier: Modifier = Modifier) {
    val display = remember(millis / MILLIS_PER_SECOND) { formatVideoTime(millis) }
    Text(
        display,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        color = Color.White,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
    )
}
