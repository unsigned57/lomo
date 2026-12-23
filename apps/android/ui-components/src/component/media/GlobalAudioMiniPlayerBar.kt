package com.lomo.ui.component.media

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.audio_mini_player_title
import com.lomo.ui.generated.resources.cd_audio_close
import com.lomo.ui.generated.resources.cd_pause_audio
import com.lomo.ui.generated.resources.cd_play_audio
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.media.LocalAudioPlayerManager
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback
import org.jetbrains.compose.resources.stringResource

/**
 * Floating Material 3 Expressive mini audio player bar.
 * Appears automatically when a voice memo is playing and its inline [AudioPlayerCard] has
 * scrolled off-screen or the user navigated to another route.
 */
@Composable
fun GlobalAudioMiniPlayerBar(modifier: Modifier = Modifier) {
    val playerManager = LocalAudioPlayerManager.current
    val currentUri by playerManager.currentPlayingUri.collectAsStateWithLifecycle()
    val isPlaying by playerManager.isPlaying.collectAsStateWithLifecycle()
    val positionMs by playerManager.playbackPosition.collectAsStateWithLifecycle()
    val durationMs by playerManager.duration.collectAsStateWithLifecycle()
    val playbackSpeed by playerManager.playbackSpeed.collectAsStateWithLifecycle()
    val hasVisibleCard by playerManager.hasVisibleActiveCard.collectAsStateWithLifecycle()
    val motion = LocalLomoMotion.current
    val haptic = LocalAppHapticFeedback.current

    val visible = currentUri != null && !hasVisibleCard
    val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(motion.layout.defaultSpatialSpec()) { it } +
            fadeIn(motion.component.defaultEffectsSpec()),
        exit = slideOutVertically(motion.layout.fastSpatialSpec()) { it } +
            fadeOut(motion.component.fastEffectsSpec()),
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                horizontal = AudioPlayerCardTokens.MiniBarHorizontalInset,
                vertical = AudioPlayerCardTokens.MiniBarBottomInset,
            ),
    ) {
        GlobalAudioMiniPlayerContent(
            isPlaying = isPlaying,
            progress = progress,
            positionMs = positionMs,
            durationMs = durationMs,
            playbackSpeed = playbackSpeed,
            onTogglePlay = {
                val activeUri = currentUri ?: return@GlobalAudioMiniPlayerContent
                haptic.medium()
                playerManager.play(activeUri)
            },
            onCycleSpeed = {
                haptic.medium()
                playerManager.setPlaybackSpeed(nextAudioPlaybackSpeed(playbackSpeed))
            },
            onStop = {
                haptic.medium()
                playerManager.stop()
            },
        )
    }
}

@Composable
private fun GlobalAudioMiniPlayerContent(
    isPlaying: Boolean,
    progress: Float,
    positionMs: Long,
    durationMs: Long,
    playbackSpeed: Float,
    onTogglePlay: () -> Unit,
    onCycleSpeed: () -> Unit,
    onStop: () -> Unit,
) {
    val locale = LocalLocale.current.platformLocale
    val timestampText = "${formatAudioTimestamp(positionMs, locale)} / ${formatAudioTimestamp(durationMs, locale)}"
    Surface(
        shape = AudioPlayerCardTokens.MiniBarShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = AudioPlayerCardTokens.MiniBarElevation,
        shadowElevation = AudioPlayerCardTokens.MiniBarElevation,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(AudioPlayerCardTokens.MiniBarProgressHeight),
                color = MaterialTheme.colorScheme.secondary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AudioPlayerCardTokens.ContentHorizontalPadding,
                        vertical = AudioPlayerCardTokens.ContentVerticalPadding,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small),
            ) {
                LomoIconButton(
                    onClick = onTogglePlay,
                    modifier = Modifier.size(AudioPlayerCardTokens.ControlButtonSize),
                ) {
                    Box(
                        modifier = Modifier
                            .size(AudioPlayerCardTokens.ControlContainerSize)
                            .background(
                                MaterialTheme.colorScheme.secondary,
                                AudioPlayerCardTokens.ControlContainerShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        LomoIcon(
                            icon = if (isPlaying) LomoIcons.Pause else LomoIcons.PlayArrow,
                            contentDescription = stringResource(
                                if (isPlaying) Res.string.cd_pause_audio else Res.string.cd_play_audio,
                            ),
                            tint = MaterialTheme.colorScheme.onSecondary,
                            modifier = Modifier.size(AudioPlayerCardTokens.ControlIconSize),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(Res.string.audio_mini_player_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = timestampText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                AudioSpeedChip(speed = playbackSpeed, onClick = onCycleSpeed)
                LomoIconButton(
                    onClick = onStop,
                    modifier = Modifier.size(AudioPlayerCardTokens.SecondaryButtonSize),
                ) {
                    LomoIcon(
                        icon = LomoIcons.Close,
                        contentDescription = stringResource(Res.string.cd_audio_close),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(AudioPlayerCardTokens.SecondaryIconSize),
                    )
                }
            }
        }
    }
}
