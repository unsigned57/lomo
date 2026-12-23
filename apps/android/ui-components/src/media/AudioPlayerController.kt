package com.lomo.ui.media

import kotlinx.coroutines.flow.StateFlow

interface AudioPlayerController {
    val currentPlayingUri: StateFlow<String?>
    val isPlaying: StateFlow<Boolean>
    val playbackPosition: StateFlow<Long>
    val duration: StateFlow<Long>
    val playbackSpeed: StateFlow<Float>
    val hasVisibleActiveCard: StateFlow<Boolean>

    /** Latest classified failure for the tapped source; null when the last attempt succeeded. */
    val failure: StateFlow<AudioPlaybackFailure?>

    fun play(uri: String)

    fun seekTo(positionMs: Long)

    fun skipBy(deltaMs: Long)

    fun setPlaybackSpeed(speed: Float)

    fun pause()

    fun stop()

    fun release()

    fun updateProgress()

    /** Registers an active on-screen AudioPlayerCard for [uri] and returns its disposal handle. */
    fun registerVisibleCard(uri: String): () -> Unit
}
