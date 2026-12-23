package com.lomo.app.presentation.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lomo.app.R
import com.lomo.app.media.ActiveVideo
import com.lomo.app.media.VideoPhase
import com.lomo.app.media.VideoPlaybackSession
import com.lomo.app.media.VideoPlaybackState
import com.lomo.app.media.VideoToggleOption
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoTextButton
import com.lomo.ui.component.media.MediaPlayerIcons
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes

private const val PLAY_GLYPH_SCALE = 0.54f

internal val VideoControlColor = Color(0xB311141A)
private val VideoControlBorder = Color.White.copy(alpha = 0.12f)
private val PlaybackSpeeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

internal fun nextPlaybackSpeed(current: Float): Float =
    PlaybackSpeeds.firstOrNull { it > current } ?: PlaybackSpeeds.first()

internal fun formatSpeedToken(speed: Float): String = speed.toString().removeSuffix(".0")

internal fun Modifier.videoPill(): Modifier =
    clip(AppShapes.Full).background(VideoControlColor).border(0.5.dp, VideoControlBorder, AppShapes.Full)

@Composable
internal fun VideoBadge(label: String, modifier: Modifier = Modifier) {
    Text(
        text = label,
        modifier = modifier.videoPill().padding(horizontal = 10.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = Color.White,
        maxLines = 1,
    )
}

@Composable
internal fun VideoPlayGlyph(pausing: Boolean, modifier: Modifier = Modifier, diameter: Dp = 54.dp) {
    Box(
        modifier = modifier.size(diameter).videoPill(),
        contentAlignment = Alignment.Center,
    ) {
        VideoPlayIcon(pausing, Modifier.size(diameter * PLAY_GLYPH_SCALE))
    }
}

@Composable
internal fun VideoPlayIcon(pausing: Boolean, modifier: Modifier = Modifier) {
    LomoIcon(
        icon = if (pausing) LomoIcons.PauseFilled else LomoIcons.PlayArrowFilled,
        contentDescription = stringResource(if (pausing) R.string.memo_pause_video else R.string.memo_play_video),
        tint = Color.White,
        modifier = modifier,
    )
}

@Composable
internal fun VideoPlayerChrome(
    video: ActiveVideo,
    state: VideoPlaybackState,
    controls: VideoControls,
    inGallery: Boolean,
) {
    val session = controls.session
    val shade = remember {
        Brush.verticalGradient(
            0f to Color.Black.copy(alpha = 0.22f),
            0.35f to Color.Transparent,
            0.65f to Color.Transparent,
            1f to Color.Black.copy(alpha = 0.25f),
        )
    }
    val inline = !video.fullscreen && !inGallery
    val inset = if (inline) 8.dp else 10.dp
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(shade).padding(inset),
        contentAlignment = Alignment.Center,
    ) {
        val narrow = inline && maxHeight < 128.dp
        val showMute = !narrow || maxWidth >= 228.dp
        if (video.phase == VideoPhase.FAILED) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.memo_video_failed), color = Color.White)
                LomoTextButton(onClick = session::togglePlayPause, modifier = Modifier.videoPill()) {
                    Text(stringResource(R.string.action_retry), color = Color.White)
                }
            }
            if (video.fullscreen) {
                FullscreenButton(session, true, Modifier.align(Alignment.TopEnd).videoPill())
            }
            return@BoxWithConstraints
        }
        if (controls.locked) {
            LomoIconButton(
                onClick = { controls.locked = false },
                modifier = Modifier.align(Alignment.CenterEnd).videoPill(),
            ) {
                LomoIcon(LomoIcons.Lock, stringResource(R.string.memo_video_unlock), tint = Color.White)
            }
            return@BoxWithConstraints
        }

        if (!narrow) {
            val diameter = if (inline) 44.dp else 54.dp
            Box(
                modifier = Modifier.padding(bottom = if (inline) 22.dp else 0.dp),
                contentAlignment = Alignment.Center,
            ) {
                VideoPlayGlyph(
                    pausing = video.showPause,
                    modifier = Modifier.clip(AppShapes.Full).clickable(
                        role = Role.Button,
                        onClick = session::togglePlayPause,
                    ),
                    diameter = diameter,
                )
                if (video.phase == VideoPhase.OPENING || video.phase == VideoPhase.BUFFERING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(diameter),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                }
            }
        }
        if (inGallery) {
            Column(
                modifier = Modifier.align(Alignment.CenterEnd).videoPill(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MuteButton(session, state.isMuted)
                PlaybackSpeedButton(session, state.playbackSpeed)
                FullscreenButton(session, false)
            }
            return@BoxWithConstraints
        }
        val shortEdge = minOf(video.width, video.height)
        if (shortEdge > 0) {
            VideoBadge("${shortEdge}P", Modifier.align(Alignment.TopStart))
        }
        VideoOptions(state, controls, !showMute, Modifier.align(Alignment.TopEnd))
        VideoTransportBar(
            video,
            state,
            controls,
            inline,
            narrow,
            showMute,
            Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun VideoOptions(
    state: VideoPlaybackState,
    controls: VideoControls,
    includeMute: Boolean,
    modifier: Modifier = Modifier,
) {
    val session = controls.session
    Box(modifier) {
        Box(
            Modifier.size(34.dp).videoPill().clickable(role = Role.Button) { controls.menuOpen = true },
            contentAlignment = Alignment.Center,
        ) {
            LomoIcon(
                LomoIcons.MoreHoriz,
                stringResource(R.string.cd_more_options),
                modifier = Modifier.size(20.dp),
                tint = Color.White,
            )
        }
        DropdownMenu(
            expanded = controls.menuOpen,
            onDismissRequest = { controls.menuOpen = false },
            shape = AppShapes.Large,
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.memo_video_speed)) },
                trailingIcon = {
                    Text(
                        stringResource(R.string.memo_video_speed_label, formatSpeedToken(state.playbackSpeed)),
                    )
                },
                onClick = { session.setPlaybackSpeed(nextPlaybackSpeed(state.playbackSpeed)) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.memo_video_loop)) },
                trailingIcon = {
                    if (state.isLooping) LomoIcon(LomoIcons.Check, null)
                },
                onClick = { session.toggleOption(VideoToggleOption.LOOP) },
            )
            if (includeMute) {
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(if (state.isMuted) R.string.memo_video_unmute else R.string.memo_video_mute),
                        )
                    },
                    onClick = { session.toggleOption(VideoToggleOption.MUTE) },
                )
            }
            if (state.isFullscreen) {
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(if (controls.fill) R.string.memo_video_fit else R.string.memo_video_fill),
                        )
                    },
                    trailingIcon = {
                        Icon(
                            if (controls.fill) MediaPlayerIcons.AspectRatioFit else MediaPlayerIcons.AspectRatioFill,
                            null,
                        )
                    },
                    onClick = {
                        controls.fill = !controls.fill
                        controls.menuOpen = false
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.memo_video_lock)) },
                    trailingIcon = { LomoIcon(LomoIcons.Lock, null) },
                    onClick = {
                        controls.menuOpen = false
                        controls.locked = true
                    },
                )
            }
        }
    }
}

@Composable
private fun PlaybackSpeedButton(session: VideoPlaybackSession, speed: Float) {
    LomoTextButton(onClick = { session.setPlaybackSpeed(nextPlaybackSpeed(speed)) }) {
        Text(stringResource(R.string.memo_video_speed_label, formatSpeedToken(speed)), color = Color.White)
    }
}

@Composable
internal fun MuteButton(session: VideoPlaybackSession, muted: Boolean) {
    LomoIconButton(onClick = { session.toggleOption(VideoToggleOption.MUTE) }) {
        Icon(
            if (muted) MediaPlayerIcons.VolumeOff else MediaPlayerIcons.VolumeUp,
            stringResource(if (muted) R.string.memo_video_unmute else R.string.memo_video_mute),
            modifier = Modifier.size(20.dp),
            tint = Color.White,
        )
    }
}

@Composable
internal fun FullscreenButton(session: VideoPlaybackSession, fullscreen: Boolean, modifier: Modifier = Modifier) {
    LomoIconButton(onClick = { session.setFullscreen(!fullscreen) }, modifier = modifier) {
        Icon(
            if (fullscreen) MediaPlayerIcons.FullscreenExit else MediaPlayerIcons.Fullscreen,
            stringResource(if (fullscreen) R.string.memo_video_exit_fullscreen else R.string.memo_video_fullscreen),
            modifier = Modifier.size(20.dp),
            tint = Color.White,
        )
    }
}
