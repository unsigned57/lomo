package com.lomo.ui.component.media

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.style.TextAlign
import java.util.Locale

internal const val AUDIO_TIME_MILLIS_PER_SECOND = 1000L
private const val AUDIO_TIME_SECONDS_PER_MINUTE = 60L

@Composable
internal fun AudioPlaybackTimestamp(
    elapsedSeconds: Long,
    durationMs: Long,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Unspecified,
) {
    val locale = LocalLocale.current.platformLocale
    val duration = remember(durationMs, locale) {
        formatAudioSeconds(durationMs / AUDIO_TIME_MILLIS_PER_SECOND, locale)
    }
    val timestamp = remember(elapsedSeconds, duration, locale) {
        "${formatAudioSeconds(elapsedSeconds, locale)} / $duration"
    }
    Text(
        text = timestamp,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = textAlign,
        maxLines = 1,
    )
}

private fun formatAudioSeconds(totalSeconds: Long, locale: Locale): String {
    val time = totalSeconds.coerceAtLeast(0L)
    return String.format(
        locale,
        "%02d:%02d",
        time / AUDIO_TIME_SECONDS_PER_MINUTE,
        time % AUDIO_TIME_SECONDS_PER_MINUTE,
    )
}
