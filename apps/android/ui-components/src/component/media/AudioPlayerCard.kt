package com.lomo.ui.component.media

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoStateContent
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.audio_speed_label
import com.lomo.ui.generated.resources.cd_audio_forward_10
import com.lomo.ui.generated.resources.cd_audio_playback_failed
import com.lomo.ui.generated.resources.cd_audio_rewind_10
import com.lomo.ui.generated.resources.cd_pause_audio
import com.lomo.ui.generated.resources.cd_play_audio
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.media.AudioPlayerController
import com.lomo.ui.media.LocalAudioPlayerManager
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import kotlin.math.abs

private const val AUDIO_SKIP_STEP_MS = 10_000L
private const val AUDIO_PLAYBACK_PROGRESS_TAG = "audio_playback_progress"
private const val AUDIO_SPEED_MATCH_EPSILON = 0.05f
private const val AUDIO_SPEED_FORMAT_EPSILON = 0.01f
private const val AUDIO_SPEED_DECIMAL_SCALE = 10f
private val AUDIO_SPEED_STEPS = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)

internal fun nextAudioPlaybackSpeed(current: Float): Float {
    val index = AUDIO_SPEED_STEPS.indexOfFirst { abs(it - current) < AUDIO_SPEED_MATCH_EPSILON }
    return if (index < 0) 1.0f else AUDIO_SPEED_STEPS[(index + 1) % AUDIO_SPEED_STEPS.size]
}

private fun formatAudioSpeedToken(speed: Float): String = when {
    abs(speed - speed.toInt()) < AUDIO_SPEED_FORMAT_EPSILON -> speed.toInt().toString()

    abs(speed * AUDIO_SPEED_DECIMAL_SCALE - (speed * AUDIO_SPEED_DECIMAL_SCALE).toInt()) < AUDIO_SPEED_FORMAT_EPSILON ->
        String.format(Locale.US, "%.1f", speed)

    else -> String.format(Locale.US, "%.2f", speed)
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun AudioPlayerCard(relativeFilePath: String, modifier: Modifier = Modifier) {
    val motion = LocalLomoMotion.current
    val playerManager = LocalAudioPlayerManager.current
    val haptic = LocalAppHapticFeedback.current
    val playDescription = stringResource(Res.string.cd_play_audio)
    val pauseDescription = stringResource(Res.string.cd_pause_audio)
    val failedDescription = stringResource(Res.string.cd_audio_playback_failed)
    val playbackState = rememberAudioPlaybackState(playerManager, relativeFilePath)

    DisposableEffect(playerManager, relativeFilePath) {
        val unregister = playerManager.registerVisibleCard(relativeFilePath)
        onDispose(unregister)
    }

    val isCurrentItem = playbackState.isCurrentItem
    val failed = playbackState.failed
    val containerColor by animateColorAsState(
        targetValue = AudioPlayerCardTokens.containerColor(
            MaterialTheme.colorScheme,
            active = isCurrentItem && !failed,
        ),
        animationSpec = motion.component.defaultEffectsSpec(),
        label = "audioCardContainerColor",
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = AudioPlayerCardTokens.ContainerMinHeight),
        color = containerColor,
        shape = AudioPlayerCardTokens.ContainerShape,
    ) {
        AudioPlayerCardBody(
            relativeFilePath = relativeFilePath,
            playbackState = playbackState,
            playDescription = playDescription,
            pauseDescription = pauseDescription,
            failedDescription = failedDescription,
            onPlayToggle = {
                haptic.medium()
                playerManager.play(relativeFilePath)
            },
            onRewind = {
                haptic.medium()
                playerManager.skipBy(-AUDIO_SKIP_STEP_MS)
            },
            onForward = {
                haptic.medium()
                playerManager.skipBy(AUDIO_SKIP_STEP_MS)
            },
            onCycleSpeed = {
                haptic.medium()
                playerManager.setPlaybackSpeed(nextAudioPlaybackSpeed(playbackState.playbackSpeed))
            },
        )
    }
}

@Composable
private fun AudioPlayerCardBody(
    relativeFilePath: String,
    playbackState: AudioPlaybackState,
    playDescription: String,
    pauseDescription: String,
    failedDescription: String,
    onPlayToggle: () -> Unit,
    onRewind: () -> Unit,
    onForward: () -> Unit,
    onCycleSpeed: () -> Unit,
) {
    val motion = LocalLomoMotion.current
    val isCurrentItem = playbackState.isCurrentItem
    val failed = playbackState.failed
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = AudioPlayerCardTokens.ContentHorizontalPadding,
                vertical = AudioPlayerCardTokens.ContentVerticalPadding,
            ),
        verticalArrangement = Arrangement.spacedBy(AppSpacing.ExtraSmall),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlaybackControlButton(
                isPlaying = isCurrentItem && playbackState.isPlaying,
                failed = failed,
                playDescription = playDescription,
                pauseDescription = pauseDescription,
                failedDescription = failedDescription,
                onClick = onPlayToggle,
            )
            Spacer(modifier = Modifier.width(AudioPlayerCardTokens.ContentSpacing))
            AudioPlaybackProgress(relativeFilePath, playbackState)
        }
        AnimatedVisibility(
            visible = isCurrentItem && !failed && relativeFilePath.isNotEmpty(),
            enter = expandVertically(motion.layout.defaultSpatialSpec()) +
                fadeIn(motion.component.defaultEffectsSpec()),
            exit = shrinkVertically(motion.layout.fastSpatialSpec()) +
                fadeOut(motion.component.fastEffectsSpec()),
        ) {
            AudioSecondaryControlsRow(
                playbackSpeed = playbackState.playbackSpeed,
                onRewind = onRewind,
                onForward = onForward,
                onCycleSpeed = onCycleSpeed,
            )
        }
    }
}

@Composable
private fun AudioSecondaryControlsRow(
    playbackSpeed: Float,
    onRewind: () -> Unit,
    onForward: () -> Unit,
    onCycleSpeed: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = AppSpacing.ExtraSmall, end = AppSpacing.ExtraSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.ExtraSmall),
        ) {
            LomoIconButton(
                onClick = onRewind,
                modifier = Modifier.size(AudioPlayerCardTokens.SecondaryButtonSize),
            ) {
                Icon(
                    imageVector = MediaPlayerIcons.Replay10,
                    contentDescription = stringResource(Res.string.cd_audio_rewind_10),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(AudioPlayerCardTokens.SecondaryIconSize),
                )
            }
            LomoIconButton(
                onClick = onForward,
                modifier = Modifier.size(AudioPlayerCardTokens.SecondaryButtonSize),
            ) {
                Icon(
                    imageVector = MediaPlayerIcons.Forward10,
                    contentDescription = stringResource(Res.string.cd_audio_forward_10),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(AudioPlayerCardTokens.SecondaryIconSize),
                )
            }
        }
        AudioSpeedChip(speed = playbackSpeed, onClick = onCycleSpeed)
    }
}

@Composable
internal fun AudioSpeedChip(speed: Float, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val active = abs(speed - 1.0f) > 0.05f
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = AppShapes.Full,
        color = if (active) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (active) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    ) {
        Text(
            text = stringResource(Res.string.audio_speed_label, formatAudioSpeedToken(speed)),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(
                horizontal = AudioPlayerCardTokens.SpeedChipHorizontalPadding,
                vertical = AudioPlayerCardTokens.SpeedChipVerticalPadding,
            ),
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
private fun rememberAudioPlaybackState(
    playerManager: AudioPlayerController,
    relativeFilePath: String,
): AudioPlaybackState {
    val playbackState by
        remember(playerManager, relativeFilePath) {
            combine(
                playerManager.currentPlayingUri,
                playerManager.failure,
            ) { currentUri, failure ->
                currentUri to failure
            }.flatMapLatest { (currentUri, failure) ->
                when {
                    failure?.source == relativeFilePath ->
                        flowOf(AudioPlaybackState(failed = true))

                    currentUri == relativeFilePath ->
                        combine(
                            playerManager.isPlaying,
                            playerManager.duration,
                            playerManager.playbackSpeed,
                        ) { isPlaying, duration, speed ->
                            AudioPlaybackState(
                                isCurrentItem = true,
                                isPlaying = isPlaying,
                                durationMs = duration,
                                playbackSpeed = speed,
                            )
                        }

                    else -> flowOf(AudioPlaybackState())
                }
            }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = AudioPlaybackState())
    return playbackState
}

@Composable
private fun PlaybackControlButton(
    isPlaying: Boolean,
    failed: Boolean,
    playDescription: String,
    pauseDescription: String,
    failedDescription: String,
    onClick: () -> Unit,
) {
    LomoIconButton(
        onClick = onClick,
        modifier = Modifier.size(AudioPlayerCardTokens.ControlButtonSize),
    ) {
        Box(
            modifier = Modifier
                .size(AudioPlayerCardTokens.ControlContainerSize)
                .background(
                    if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondary,
                    AudioPlayerCardTokens.ControlContainerShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            LomoStateContent(
                state = isPlaying to failed,
                contentKey = { it },
            ) { (playing, error) ->
                LomoIcon(
                    icon = when {
                        error -> LomoIcons.Error
                        playing -> LomoIcons.Pause
                        else -> LomoIcons.PlayArrow
                    },
                    contentDescription = when {
                        error -> failedDescription
                        playing -> pauseDescription
                        else -> playDescription
                    },
                    tint = if (error) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondary
                    },
                    modifier = Modifier.size(AudioPlayerCardTokens.ControlIconSize),
                )
            }
        }
    }
}

/** Only the active timeline subscribes to position. Animation samples are read at draw time. */
@Composable
private fun RowScope.AudioPlaybackProgress(relativeFilePath: String, playback: AudioPlaybackState) {
    val player = LocalAudioPlayerManager.current
    val haptic = LocalAppHapticFeedback.current
    val active = playback.isCurrentItem && playback.durationMs > 0L
    val duration = if (active) playback.durationMs else 0L
    val position = if (active) player.playbackPosition.collectAsStateWithLifecycle().value else 0L
    var scrubbing by remember(relativeFilePath, active) { mutableStateOf(false) }
    var fraction by remember(relativeFilePath, active) { mutableFloatStateOf(0f) }
    val progress = animateFloatAsState(
        targetValue = if (active) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
        animationSpec = LocalLomoMotion.current.layout.defaultSpatialSpec(),
        label = "audioPlaybackProgress",
    )
    InteractiveWavyProgressBar(
        progress = { if (scrubbing) fraction else progress.value.coerceIn(0f, 1f) },
        active = active,
        animatedWave = playback.isPlaying,
        canSeek = active && !playback.failed,
        onScrub = {
            scrubbing = true
            fraction = it
        },
        onScrubCommit = {
            scrubbing = false
            haptic.medium()
            player.seekTo((duration * it).toLong())
        },
    )
    Spacer(modifier = Modifier.width(AudioPlayerCardTokens.ContentSpacing))
    val displayPosition = if (scrubbing) (duration * fraction).toLong() else position
    AudioPlaybackTimestamp(
        elapsedSeconds = displayPosition / AUDIO_TIME_MILLIS_PER_SECOND,
        durationMs = duration,
        modifier = Modifier.widthIn(min = AudioPlayerCardTokens.TimestampMinWidth),
        textAlign = TextAlign.End,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RowScope.InteractiveWavyProgressBar(
    progress: () -> Float,
    active: Boolean,
    animatedWave: Boolean,
    canSeek: Boolean,
    onScrub: (Float) -> Unit,
    onScrubCommit: (Float) -> Unit,
) {
    val scrub by rememberUpdatedState(onScrub)
    val commit by rememberUpdatedState(onScrubCommit)
    var widthPx by remember { mutableFloatStateOf(1f) }
    var lastFraction by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = Modifier
            .weight(1f)
            .height(AudioPlayerCardTokens.ProgressTouchHeight)
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(canSeek) {
                if (!canSeek) return@pointerInput
                detectTapGestures { offset ->
                    val fraction = (offset.x / widthPx).coerceIn(0f, 1f)
                    commit(fraction)
                }
            }
            .pointerInput(canSeek) {
                if (!canSeek) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        lastFraction = (offset.x / widthPx).coerceIn(0f, 1f)
                        scrub(lastFraction)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        lastFraction = (change.position.x / widthPx).coerceIn(0f, 1f)
                        scrub(lastFraction)
                    },
                    onDragEnd = { commit(lastFraction) },
                    onDragCancel = { commit(lastFraction) },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        LinearWavyProgressIndicator(
            progress = progress,
            modifier = Modifier
                .fillMaxWidth()
                .height(AudioPlayerCardTokens.ProgressHeight)
                .testTag(AUDIO_PLAYBACK_PROGRESS_TAG),
            amplitude = { if (animatedWave) 0.14f + (it * 0.08f) else 0f },
            wavelength = AudioPlayerCardTokens.ProgressWavelength,
            waveSpeed = if (animatedWave) AudioPlayerCardTokens.ProgressWaveSpeed else 0.dp,
            color = if (active) {
                MaterialTheme.colorScheme.secondary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
            trackColor = AudioPlayerCardTokens.progressTrackColor(
                MaterialTheme.colorScheme,
                active = active,
            ),
        )
    }
}

private data class AudioPlaybackState(
    val isCurrentItem: Boolean = false,
    val isPlaying: Boolean = false,
    val failed: Boolean = false,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
)
