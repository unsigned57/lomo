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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLocale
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

private const val AUDIO_TIME_MILLIS_PER_SECOND = 1000L
private const val AUDIO_TIME_SECONDS_PER_MINUTE = 60L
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

internal fun formatAudioSpeedToken(speed: Float): String = when {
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
    val durationMs = playbackState.durationMs

    var isScrubbing by remember(relativeFilePath) { mutableStateOf(false) }
    var scrubFraction by remember(relativeFilePath) { mutableFloatStateOf(0f) }

    val targetProgress = if (isScrubbing) scrubFraction else playbackState.progress.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = motion.layout.defaultSpatialSpec(),
        label = "audioPlaybackProgress",
    )
    val displayProgress = if (isScrubbing) scrubFraction else animatedProgress.coerceIn(0f, 1f)
    val displayPositionMs = when {
        !isCurrentItem -> 0L
        isScrubbing && durationMs > 0L -> (durationMs * scrubFraction).toLong()
        else -> playbackState.positionMs
    }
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
            displayProgress = displayProgress,
            displayPositionMs = displayPositionMs,
            playDescription = playDescription,
            pauseDescription = pauseDescription,
            failedDescription = failedDescription,
            onPlayToggle = {
                haptic.medium()
                playerManager.play(relativeFilePath)
            },
            onScrubStart = { fraction ->
                isScrubbing = true
                scrubFraction = fraction
            },
            onScrubMove = { fraction -> scrubFraction = fraction },
            onScrubCommit = { fraction ->
                isScrubbing = false
                haptic.medium()
                playerManager.seekTo((durationMs * fraction).toLong())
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
    displayProgress: Float,
    displayPositionMs: Long,
    playDescription: String,
    pauseDescription: String,
    failedDescription: String,
    onPlayToggle: () -> Unit,
    onScrubStart: (Float) -> Unit,
    onScrubMove: (Float) -> Unit,
    onScrubCommit: (Float) -> Unit,
    onRewind: () -> Unit,
    onForward: () -> Unit,
    onCycleSpeed: () -> Unit,
) {
    val motion = LocalLomoMotion.current
    val isCurrentItem = playbackState.isCurrentItem
    val failed = playbackState.failed
    val durationMs = playbackState.durationMs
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
            InteractiveWavyProgressBar(
                progress = displayProgress,
                active = isCurrentItem && durationMs > 0L,
                animatedWave = isCurrentItem && playbackState.isPlaying,
                canSeek = isCurrentItem && durationMs > 0L && !failed,
                onScrubStart = onScrubStart,
                onScrubMove = onScrubMove,
                onScrubCommit = onScrubCommit,
            )
            Spacer(modifier = Modifier.width(AudioPlayerCardTokens.ContentSpacing))
            PlaybackTimestamp(
                positionMs = displayPositionMs,
                durationMs = if (isCurrentItem) durationMs else 0L,
            )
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
                            playerManager.playbackPosition,
                            playerManager.duration,
                            playerManager.playbackSpeed,
                        ) { isPlaying, position, duration, speed ->
                            AudioPlaybackState(
                                isCurrentItem = true,
                                isPlaying = isPlaying,
                                positionMs = position,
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RowScope.InteractiveWavyProgressBar(
    progress: Float,
    active: Boolean,
    animatedWave: Boolean,
    canSeek: Boolean,
    onScrubStart: (Float) -> Unit,
    onScrubMove: (Float) -> Unit,
    onScrubCommit: (Float) -> Unit,
) {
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
                    onScrubCommit(fraction)
                }
            }
            .pointerInput(canSeek) {
                if (!canSeek) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        lastFraction = (offset.x / widthPx).coerceIn(0f, 1f)
                        onScrubStart(lastFraction)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        lastFraction = (change.position.x / widthPx).coerceIn(0f, 1f)
                        onScrubMove(lastFraction)
                    },
                    onDragEnd = { onScrubCommit(lastFraction) },
                    onDragCancel = { onScrubCommit(lastFraction) },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        LinearWavyProgressIndicator(
            progress = { progress },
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

@Composable
private fun PlaybackTimestamp(positionMs: Long, durationMs: Long) {
    val locale = LocalLocale.current.platformLocale
    Text(
        text = "${formatAudioTimestamp(positionMs, locale)} / ${formatAudioTimestamp(durationMs, locale)}",
        modifier = Modifier.widthIn(min = AudioPlayerCardTokens.TimestampMinWidth),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.End,
    )
}

internal fun formatAudioTimestamp(positionMs: Long, locale: Locale): String {
    val totalSeconds = positionMs.coerceAtLeast(0L) / AUDIO_TIME_MILLIS_PER_SECOND
    val minutes = totalSeconds / AUDIO_TIME_SECONDS_PER_MINUTE
    val seconds = totalSeconds % AUDIO_TIME_SECONDS_PER_MINUTE
    return String.format(locale, "%02d:%02d", minutes, seconds)
}

private data class AudioPlaybackState(
    val isCurrentItem: Boolean = false,
    val isPlaying: Boolean = false,
    val failed: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
) {
    val progress: Float
        get() = if (isCurrentItem && durationMs > 0L) {
            positionMs.toFloat() / durationMs.toFloat()
        } else {
            0f
        }
}
