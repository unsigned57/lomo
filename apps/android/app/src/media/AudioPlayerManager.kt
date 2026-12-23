package com.lomo.app.media

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lomo.domain.model.MediaClass
import com.lomo.domain.repository.MediaSourceResolver
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.ui.media.AudioPlaybackFailure
import com.lomo.ui.media.AudioPlayerController
import com.lomo.ui.media.classifyPlaybackStartFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

private const val AUDIO_PLAYER_MANAGER_TAG = "AudioPlayerManager"
private const val AUDIO_PROGRESS_UPDATE_INTERVAL_MS = 100L
private const val AUDIO_MIN_SPEED = 0.5f
private const val AUDIO_MAX_SPEED = 2.0f

class AudioPlayerManager(
    context: Context,
    private val uriResolver: MediaSourceResolver,
    private val onWillStartPlayback: () -> Unit = {},
) : AudioPlayerController {
    private var player: ExoPlayer? = null

    private val _currentPlayingUri = MutableStateFlow<String?>(null)
    override val currentPlayingUri: StateFlow<String?> = _currentPlayingUri.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playbackPosition = MutableStateFlow(0L)
    override val playbackPosition: StateFlow<Long> = _playbackPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    override val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1f)
    override val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _hasVisibleActiveCard = MutableStateFlow(false)
    override val hasVisibleActiveCard: StateFlow<Boolean> = _hasVisibleActiveCard.asStateFlow()

    private val _failure = MutableStateFlow<AudioPlaybackFailure?>(null)
    override val failure: StateFlow<AudioPlaybackFailure?> = _failure.asStateFlow()

    private val visibleCardCounts = ConcurrentHashMap<String, Int>()
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        logAudioPlayerError("Audio player coroutine failed", throwable)
    }

    private var scopeJob = SupervisorJob()
    private var scope = createAudioPlayerScope(scopeJob, coroutineExceptionHandler)
    private var progressUpdateJob: Job? = null

    private val ensureActiveScope: () -> Unit = {
        if (!scopeJob.isActive) {
            scopeJob = SupervisorJob()
            scope = createAudioPlayerScope(scopeJob, coroutineExceptionHandler)
        }
    }

    private val refreshVisibility: () -> Unit = {
        val uri = _currentPlayingUri.value
        _hasVisibleActiveCard.value = uri != null && (visibleCardCounts[uri] ?: 0) > 0
    }

    private val stopProgressUpdates: () -> Unit = {
        progressUpdateJob?.cancel()
        progressUpdateJob = null
    }

    private val startProgressUpdates: () -> Unit = {
        if (progressUpdateJob?.isActive != true) {
            ensureActiveScope()
            progressUpdateJob = scope.launch {
                while (isActive && player?.isPlaying == true) {
                    updateProgress()
                    delay(AUDIO_PROGRESS_UPDATE_INTERVAL_MS)
                }
            }
        }
    }

    private val ensurePlayer: () -> ExoPlayer = {
        player ?: buildAudioExoPlayer(
            context = context,
            onIsPlayingChanged = { playing ->
                _isPlaying.value = playing
                if (playing) {
                    startProgressUpdates()
                } else {
                    updateProgress()
                    stopProgressUpdates()
                }
            },
            onEnded = {
                stopProgressUpdates()
                _currentPlayingUri.value = null
                _isPlaying.value = false
                _playbackPosition.value = 0L
                refreshVisibility()
            },
            onDurationChanged = { updateProgress() },
            onError = { error ->
                val source = _currentPlayingUri.value.orEmpty()
                stopProgressUpdates()
                _currentPlayingUri.value = null
                _isPlaying.value = false
                refreshVisibility()
                _failure.value = if (error.cause is SecurityException) {
                    AudioPlaybackFailure.PermissionDenied(source)
                } else {
                    AudioPlaybackFailure.Playback(source)
                }
                logAudioPlayerError("Playback failed", error)
            },
        ).also { player = it }
    }

    val cancelScope: () -> Unit = {
        stopProgressUpdates()
        scopeJob.cancel()
    }

    override fun play(uri: String) {
        ensureActiveScope()
        scope.launch {
            val resolvedUri = uriResolver.resolvePlayback(uri, MediaClass.AUDIO)
            if (resolvedUri == null) {
                _failure.value = AudioPlaybackFailure.Resolve(uri)
                return@launch
            }
            _failure.value = null
            val currentPlayer = ensurePlayer()
            if (_currentPlayingUri.value == uri && currentPlayer.currentMediaItem?.mediaId == resolvedUri) {
                if (currentPlayer.isPlaying) {
                    currentPlayer.pause()
                } else {
                    onWillStartPlayback()
                    currentPlayer.play()
                }
            } else {
                onWillStartPlayback()
                runCatching {
                    stopProgressUpdates()
                    currentPlayer.stop()
                    _playbackPosition.value = 0L
                    _duration.value = 0L
                    currentPlayer.setMediaItem(
                        MediaItem.Builder().setUri(resolvedUri).setMediaId(resolvedUri).build(),
                    )
                    currentPlayer.setPlaybackSpeed(_playbackSpeed.value)
                    currentPlayer.prepare()
                    currentPlayer.play()
                    _currentPlayingUri.value = uri
                    refreshVisibility()
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    _currentPlayingUri.value = null
                    _isPlaying.value = false
                    refreshVisibility()
                    _failure.value = classifyPlaybackStartFailure(uri, throwable)
                    logAudioPlayerError("Failed to start playback", throwable)
                }
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        val currentPlayer = player ?: return
        val maxDuration = currentPlayer.duration.takeIf { it > 0L } ?: _duration.value
        val clamped = if (maxDuration > 0L) positionMs.coerceIn(0L, maxDuration) else positionMs.coerceAtLeast(0L)
        currentPlayer.seekTo(clamped)
        _playbackPosition.value = clamped
    }

    override fun skipBy(deltaMs: Long) {
        val current = player?.currentPosition ?: _playbackPosition.value
        seekTo(current + deltaMs)
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(AUDIO_MIN_SPEED, AUDIO_MAX_SPEED)
        _playbackSpeed.value = clamped
        player?.setPlaybackSpeed(clamped)
    }

    override fun pause() {
        player?.pause()
    }

    override fun stop() {
        stopProgressUpdates()
        player?.stop()
        _currentPlayingUri.value = null
        _isPlaying.value = false
        _playbackPosition.value = 0L
        _duration.value = 0L
        _failure.value = null
        refreshVisibility()
    }

    override fun release() {
        cancelScope()
        player?.release()
        player = null
        _currentPlayingUri.value = null
        _isPlaying.value = false
        _playbackPosition.value = 0L
        _duration.value = 0L
        _failure.value = null
        refreshVisibility()
    }

    override fun updateProgress() {
        player?.let { active ->
            _playbackPosition.value = active.currentPosition
            val activeDuration = active.duration
            if (activeDuration > 0L) _duration.value = activeDuration
        }
    }

    override fun registerVisibleCard(uri: String): () -> Unit {
        visibleCardCounts.compute(uri) { _, count -> (count ?: 0) + 1 }
        refreshVisibility()
        return {
            visibleCardCounts.compute(uri) { _, count ->
                val next = (count ?: 1) - 1
                if (next <= 0) null else next
            }
            refreshVisibility()
        }
    }
}

private fun buildAudioExoPlayer(
    context: Context,
    onIsPlayingChanged: (Boolean) -> Unit,
    onEnded: () -> Unit,
    onDurationChanged: () -> Unit,
    onError: (androidx.media3.common.PlaybackException) -> Unit,
): ExoPlayer {
    val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
        .build()
    return ExoPlayer.Builder(context)
        .setAudioAttributes(audioAttributes, true)
        .setHandleAudioBecomingNoisy(true)
        .build()
        .apply {
            addListener(
                object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) = onIsPlayingChanged(isPlaying)

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) onEnded()
                        onDurationChanged()
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) = onError(error)
                },
            )
        }
}

private fun createAudioPlayerScope(
    job: Job,
    coroutineExceptionHandler: CoroutineExceptionHandler,
    dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
): CoroutineScope =
    // behavior-contract: unmanaged-scope-ok: process-lifetime audio player progress ticker bound to the player job
    CoroutineScope(dispatcherProvider.main + job + coroutineExceptionHandler)

private fun logAudioPlayerError(message: String, throwable: Throwable? = null) {
    if (throwable == null) {
        Timber.tag(AUDIO_PLAYER_MANAGER_TAG).e(message)
    } else {
        Timber.tag(AUDIO_PLAYER_MANAGER_TAG).e(throwable, message)
    }
}
