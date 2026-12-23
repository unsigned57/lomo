package com.lomo.app.media

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lomo.domain.model.MediaClass
import com.lomo.domain.repository.MediaSourceResolver
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

private const val VIDEO_MIN_SPEED = 0.5f
private const val VIDEO_MAX_SPEED = 2.0f

/** Two visible cards can link the same file. Only the tapped card owns the surface. */
internal class VideoSlot(val source: String)

internal enum class VideoPhase { OPENING, BUFFERING, PLAYING, PAUSED, ENDED, FAILED }

internal data class ActiveVideo(
    val slot: VideoSlot,
    val phase: VideoPhase,
    val fullscreen: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
) {
    val showPause: Boolean
        get() = phase == VideoPhase.PLAYING || phase == VideoPhase.BUFFERING || phase == VideoPhase.OPENING
}

internal data class VideoPlaybackState(
    val active: ActiveVideo? = null,
    val playbackSpeed: Float = 1f,
    val temporarySpeed: Float? = null,
    val isMuted: Boolean = false,
    val isLooping: Boolean = false,
) {
    val effectiveSpeed: Float get() = temporarySpeed ?: playbackSpeed
    val isFullscreen: Boolean get() = active?.fullscreen == true
}

/**
 * One Media3 player for the selected card, including its fullscreen presentation.
 * Only the visible time bar observes progress. The feed sees playback transitions only.
 */
internal class VideoPlaybackSession(
    context: Context,
    resolver: MediaSourceResolver,
    dispatchers: DispatcherProvider,
    scope: CoroutineScope,
    duration: (String) -> Long?,
    onWillStartPlayback: () -> Unit,
) {
    private val mutableState = MutableStateFlow(VideoPlaybackState())
    val state: StateFlow<VideoPlaybackState> = mutableState.asStateFlow()

    private val playback = VideoPlayer(context, resolver, dispatchers, scope, onWillStartPlayback, mutableState)
    private val newPreviews = { VideoMetadataCache(resolver, dispatchers, duration) }
    var previews by mutableStateOf(newPreviews())
        private set

    private val mounted = mutableSetOf<VideoSlot>()
    val player: Player? get() = playback.player

    fun attach(slot: VideoSlot) {
        mounted.add(slot)
        val active = state.value.active ?: return
        if (active.fullscreen && active.slot !in mounted && active.slot.source == slot.source) {
            mutableState.updateVideo { it.copy(slot = slot) }
        }
    }

    fun detach(slot: VideoSlot) {
        mounted.remove(slot)
        val active = state.value.active ?: return
        if (active.slot === slot && !active.fullscreen) playback.stop()
    }

    fun play(slot: VideoSlot) {
        if (slot !in mounted) return
        val current = state.value.active
        if (current?.fullscreen == true) return
        if (current?.slot !== slot) {
            playback.open(ActiveVideo(slot, VideoPhase.OPENING))
        } else if (!current.showPause) {
            playback.resume(current)
        }
    }

    fun togglePlayPause() {
        val video = state.value.active ?: return
        if (video.showPause) pause() else playback.resume(video)
    }

    fun pause() = playback.pause()

    fun seek(positionMs: Long, relative: Boolean = false) {
        val current = player ?: return
        if (!current.isCurrentMediaItemSeekable || current.duration <= 0L) return
        val target = if (relative) current.currentPosition + positionMs else positionMs
        current.seekTo(target.coerceIn(0L, current.duration))
    }

    fun setPlaybackSpeed(speed: Float) {
        require(speed.isFinite())
        mutableState.update { it.copy(playbackSpeed = speed.coerceIn(VIDEO_MIN_SPEED, VIDEO_MAX_SPEED)) }
        player?.setPlaybackSpeed(state.value.effectiveSpeed)
    }

    fun setTemporarySpeed(speed: Float?) {
        require(speed == null || speed in VIDEO_MIN_SPEED..VIDEO_MAX_SPEED)
        mutableState.update { it.copy(temporarySpeed = speed) }
        player?.setPlaybackSpeed(state.value.effectiveSpeed)
    }

    fun toggleOption(option: VideoToggleOption) {
        when (option) {
            VideoToggleOption.MUTE -> {
                mutableState.update { it.copy(isMuted = !it.isMuted) }
                player?.volume = if (state.value.isMuted) 0f else 1f
            }

            VideoToggleOption.LOOP -> {
                mutableState.update { it.copy(isLooping = !it.isLooping) }
                player?.repeatMode = if (state.value.isLooping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            }
        }
    }

    fun setFullscreen(fullscreen: Boolean) {
        val current = state.value.active ?: return
        if (!fullscreen && current.slot !in mounted) {
            playback.stop()
            return
        }
        setTemporarySpeed(null)
        mutableState.updateVideo { it.copy(fullscreen = fullscreen) }
    }

    fun release() {
        playback.stop()
        mounted.clear()
        previews = newPreviews()
        mutableState.value = VideoPlaybackState()
    }
}

/** Owns the one in-flight source lookup and its Media3 instance. */
private class VideoPlayer(
    private val context: Context,
    private val resolver: MediaSourceResolver,
    private val dispatchers: DispatcherProvider,
    private val scope: CoroutineScope,
    private val onWillStartPlayback: () -> Unit,
    private val mutableState: MutableStateFlow<VideoPlaybackState>,
) {
    var player: Player? = null
        private set
    private var loadJob: Job? = null

    fun open(video: ActiveVideo) {
        clearPlayer()
        onWillStartPlayback()
        mutableState.update { it.copy(active = video.copy(phase = VideoPhase.OPENING), temporarySpeed = null) }
        loadJob = scope.launch(dispatchers.main) {
            try {
                val resolved = resolver.resolvePlayback(video.slot.source, MediaClass.VIDEO)
                ensureActive()
                if (resolved == null) {
                    mutableState.updateVideo { it.copy(phase = VideoPhase.FAILED) }
                    return@launch
                }
                prepare(resolved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                Timber.w(error, "Opening video failed")
                releasePlayer()
                mutableState.updateVideo { it.copy(phase = VideoPhase.FAILED) }
            }
        }
    }

    private fun prepare(uri: String) {
        val audio = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(audio, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        this.player = player
        player.addListener(
            object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (player === this@VideoPlayer.player) publishPlayback(player)
                }
            },
        )
        val options = mutableState.value
        player.setMediaItem(MediaItem.fromUri(uri.toPlayableMediaUri()))
        player.repeatMode = if (options.isLooping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.volume = if (options.isMuted) 0f else 1f
        player.setPlaybackSpeed(options.effectiveSpeed)
        player.playWhenReady = true
        player.prepare()
        publishPlayback(player)
    }

    private fun publishPlayback(player: Player) {
        val phase = when {
            player.playerError != null -> VideoPhase.FAILED
            player.playbackState == Player.STATE_ENDED -> VideoPhase.ENDED
            !player.playWhenReady -> VideoPhase.PAUSED
            player.isPlaying -> VideoPhase.PLAYING
            player.playbackState == Player.STATE_BUFFERING -> VideoPhase.BUFFERING
            else -> VideoPhase.PAUSED
        }
        val size = player.videoSize
        mutableState.updateVideo { it.copy(phase = phase, width = size.width, height = size.height) }
    }

    fun resume(video: ActiveVideo) {
        val current = player
        if (video.phase == VideoPhase.FAILED || current == null) {
            open(video)
            return
        }
        onWillStartPlayback()
        if (video.phase == VideoPhase.ENDED) current.seekTo(0L)
        current.play()
    }

    fun pause() {
        val video = mutableState.value.active ?: return
        if (video.phase == VideoPhase.OPENING) {
            loadJob?.cancel()
            mutableState.updateVideo { it.copy(phase = VideoPhase.PAUSED) }
        }
        player?.pause()
    }

    private fun releasePlayer() {
        val previous = player
        player = null
        previous?.release()
    }

    private fun clearPlayer() {
        loadJob?.cancel()
        loadJob = null
        releasePlayer()
    }

    fun stop() {
        clearPlayer()
        mutableState.update { it.copy(active = null, temporarySpeed = null) }
    }
}

private inline fun MutableStateFlow<VideoPlaybackState>.updateVideo(transform: (ActiveVideo) -> ActiveVideo) {
    update { current -> current.copy(active = current.active?.let(transform)) }
}

internal enum class VideoToggleOption { MUTE, LOOP }
