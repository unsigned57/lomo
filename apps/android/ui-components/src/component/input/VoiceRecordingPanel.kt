package com.lomo.ui.component.input

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.unit.dp
import com.lomo.ui.component.common.LomoFilledIconButton
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.LomoSheetDragHandle
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.cd_cancel_recording
import com.lomo.ui.generated.resources.cd_stop_recording
import com.lomo.ui.generated.resources.recording_in_progress
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing

private const val MILLIS_PER_SECOND = 1000
private const val SECONDS_PER_MINUTE = 60
private const val MIN_RECORDING_AMPLITUDE = 0
private const val MAX_RECORDING_AMPLITUDE = 32767
private const val MIN_WAVEFORM_WIDTH = 50
private const val WAVEFORM_WIDTH_RANGE = 200
data class VoiceRecordingPanelState(val recordingDuration: Long = 0L, val recordingAmplitude: Int? = null)

data class VoiceRecordingPanelCallbacks(val onCancel: () -> Unit, val onStop: () -> Unit)

@Composable
fun VoiceRecordingPanel(
    state: VoiceRecordingPanelState,
    callbacks: VoiceRecordingPanelCallbacks,
    modifier: Modifier = Modifier,
) {
    val totalSeconds = state.recordingDuration / MILLIS_PER_SECOND
    val minutes = totalSeconds / SECONDS_PER_MINUTE
    val seconds = totalSeconds % SECONDS_PER_MINUTE
    val locale = LocalLocale.current.platformLocale

    Column(
        modifier =
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = AppSpacing.Small),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        LomoSheetDragHandle()
        Text(
            text =
            org.jetbrains.compose.resources.stringResource(Res.string.recording_in_progress),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )

        Spacer(modifier = Modifier.height(AppSpacing.Medium))

        Text(
            text = String.format(locale, "%02d:%02d", minutes, seconds),
            style = MaterialTheme.typography.displayMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(AppSpacing.Large))

        Row(
            modifier =
            Modifier
                .fillMaxWidth()
                .height(InputSheetTokens.RecordingTrackHeight)
                .background(
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                    AppShapes.Medium,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            state.recordingAmplitude?.let { amplitude ->
                RecordingAmplitudeBar(width = calculateWaveformWidth(amplitude))
            }
        }

        Spacer(modifier = Modifier.height(AppSpacing.Large))

        VoiceRecordingControls(callbacks = callbacks)
    }
}

@Composable
private fun RecordingAmplitudeBar(width: Float) {
    val maxWidth = (MIN_WAVEFORM_WIDTH + WAVEFORM_WIDTH_RANGE).toFloat()
    val scaleFraction = (width / maxWidth).coerceIn(0f, 1f)
    Box(
        modifier =
        Modifier
            .width(maxWidth.dp)
            .height(InputSheetTokens.RecordingWaveformHeight)
            .graphicsLayer { scaleX = scaleFraction }
            .background(MaterialTheme.colorScheme.primary, AppShapes.ExtraSmall),
    )
}

@Composable
private fun VoiceRecordingControls(callbacks: VoiceRecordingPanelCallbacks) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LomoIconButton(
            onClick = callbacks.onCancel,
            modifier = Modifier.size(InputSheetTokens.RecordingCancelButtonSize),
        ) {
            LomoIcon(
                LomoIcons.Close,
                contentDescription =
                org.jetbrains.compose.resources.stringResource(
                    Res.string.cd_cancel_recording,
                ),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(InputSheetTokens.RecordingCancelIconSize),
            )
        }

        LomoFilledIconButton(
            onClick = callbacks.onStop,
            modifier = Modifier.size(InputSheetTokens.RecordingStopButtonSize),
            colors =
            androidx.compose.material3.IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primary,
            ),
        ) {
            LomoIcon(
                LomoIcons.Stop,
                contentDescription =
                org.jetbrains.compose.resources.stringResource(
                    Res.string.cd_stop_recording,
                ),
                modifier = Modifier.size(InputSheetTokens.RecordingStopIconSize),
            )
        }
    }
}

private fun calculateWaveformWidth(recordingAmplitude: Int): Float {
    val normalizedAmplitude =
        recordingAmplitude
            .coerceIn(MIN_RECORDING_AMPLITUDE, MAX_RECORDING_AMPLITUDE)
            .toFloat() / MAX_RECORDING_AMPLITUDE.toFloat()
    return MIN_WAVEFORM_WIDTH + (normalizedAmplitude * WAVEFORM_WIDTH_RANGE)
}
