package com.lomo.app.presentation.markdown

import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import coil3.compose.AsyncImage
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.app.media.ActiveVideo
import com.lomo.app.media.VideoPhase
import com.lomo.app.media.VideoPlaybackSession
import com.lomo.app.media.VideoPlaybackState
import com.lomo.app.media.VideoPreview
import com.lomo.app.media.VideoSlot
import com.lomo.app.util.videoExtension
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.theme.AppShapes
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import java.util.Locale

private const val VIDEO_ASPECT_RATIO = 16f / 9f
private const val HIDE_CONTROLS_MS = 3_000L
private const val SEEK_STEP_MS = 10_000L

@Composable
private fun rememberVideoMediaInfo(source: String): VideoPreview.Cover? {
    val cache = koinInject<VideoPlaybackSession>().previews
    return key(cache, source) {
        val loaded by produceState<VideoPreview?>(initialValue = cache.peek(source)) {
            if (value == null) value = cache.load(source)
        }
        loaded as? VideoPreview.Cover
    }
}

@Composable
internal fun MemoVideoPoster(source: String, modifier: Modifier = Modifier, showDurationBadge: Boolean = true) {
    val info = rememberVideoMediaInfo(source)
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        VideoCover(info, ContentScale.Crop)
        VideoPlayGlyph(pausing = false)
        if (showDurationBadge) {
            val label = info?.durationMs?.let(::formatVideoTime) ?: source.videoExtension()?.uppercase(Locale.ROOT)
            if (label != null) {
                VideoBadge(label, Modifier.align(Alignment.TopStart).padding(10.dp))
            }
        }
    }
}

@Composable
private fun VideoCover(info: VideoPreview.Cover?, scale: ContentScale) {
    AsyncImage(
        model = info?.resolvedUri,
        contentDescription = null,
        contentScale = scale,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
internal fun MemoVideo(source: String, modifier: Modifier = Modifier) {
    MemoVideoTile(
        source = source,
        modifier = modifier.fillMaxWidth().aspectRatio(VIDEO_ASPECT_RATIO).clip(AppShapes.LargeIncreased),
    )
}

/** Gallery chrome is controlled by the pager and must leave its top and bottom actions free. */
internal data class ReelChrome(val visible: Boolean, val toggle: () -> Unit)

@Composable
internal fun MemoVideoTile(source: String, modifier: Modifier = Modifier, reel: ReelChrome? = null) {
    val session = koinInject<VideoPlaybackSession>()
    val slot = remember(session.previews, source) { VideoSlot(source) }
    val state by session.state.collectAsStateWithLifecycle()
    DisposableEffect(slot) {
        session.attach(slot)
        if (reel != null) session.play(slot)
        onDispose { session.detach(slot) }
    }
    val active = state.active
    if (active?.slot === slot && !active.fullscreen) {
        key(slot) {
            VideoCanvas(session, active, state, modifier, reel)
        }
    } else {
        MemoVideoPoster(
            source = source,
            modifier = modifier.clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.memo_play_video),
                onClick = { session.play(slot) },
            ),
        )
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun VideoCanvas(
    session: VideoPlaybackSession,
    video: ActiveVideo,
    state: VideoPlaybackState,
    modifier: Modifier = Modifier,
    reel: ReelChrome? = null,
) {
    val player = session.player
    val cover = rememberVideoMediaInfo(video.slot.source)
    val hud = remember { VideoGestureHudState() }
    val controls = remember(session) { VideoControls(session) }
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AudioManager::class.java) }
    val currentReel by rememberUpdatedState(reel)
    val gestures = remember(session) {
        VideoGestureCallbacks(
            onSingleTap = {
                val gallery = currentReel
                if (gallery != null) gallery.toggle() else controls.visible = !controls.visible
            },
            onDoubleTapCenter = session::togglePlayPause,
            onSeekBackward = { session.seek(-SEEK_STEP_MS, relative = true) },
            onSeekForward = { session.seek(SEEK_STEP_MS, relative = true) },
            onTemporarySpeed = session::setTemporarySpeed,
            onScrubCommit = { session.seek(it) },
        )
    }
    if (video.fullscreen) {
        FullscreenImmersiveEffect(landscape = controls.landscape ?: (video.width >= video.height))
    }
    VideoSdrWindowGuard()
    LaunchedEffect(video.phase) {
        if (video.phase != VideoPhase.PLAYING) controls.visible = true
    }
    LaunchedEffect(controls.visible, controls.busy, video.phase, hud.kind) {
        if (controls.visible && video.phase == VideoPhase.PLAYING && !controls.busy &&
            hud.kind == VideoGestureHudKind.NONE
        ) {
            delay(HIDE_CONTROLS_MS)
            controls.visible = false
        }
    }

    Box(
        modifier = modifier.benchmarkAnchor(BenchmarkAnchorContract.VIDEO_SURFACE)
            .background(Color.Black).then(if (video.showPause) Modifier.keepScreenOn() else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (player != null && video.phase != VideoPhase.FAILED) {
            val canvasModifier = if (hud.zoomScale != 1f) {
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = hud.zoomScale
                    scaleY = hud.zoomScale
                }
            } else {
                Modifier.fillMaxSize()
            }
            ContentFrame(
                player = player,
                modifier = canvasModifier,
                surfaceType = SURFACE_TYPE_SURFACE_VIEW,
                contentScale = if (controls.fill) ContentScale.Crop else ContentScale.Fit,
                keepContentOnReset = true,
                shutter = { VideoCover(cover, ContentScale.Fit) },
            )
        } else {
            VideoCover(cover, ContentScale.Fit)
        }
        Box(
            Modifier.fillMaxSize().videoPlayerGestures(
                player = player,
                enabled = !controls.locked && video.phase != VideoPhase.FAILED,
                fullscreen = video.fullscreen,
                hudState = hud,
                activity = LocalActivity.current,
                audioManager = manager,
                callbacks = gestures,
            ),
        )
        val safeArea = if (video.fullscreen) Modifier.windowInsetsPadding(WindowInsets.displayCutout) else Modifier
        AnimatedVisibility(
            visible = (reel?.visible ?: controls.visible) || video.phase == VideoPhase.FAILED,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = safeArea.fillMaxSize(),
        ) {
            VideoPlayerChrome(video, state, controls, inGallery = reel != null)
        }
        VideoGestureHudOverlay(hud)
    }
}

@Composable
private fun VideoSdrWindowGuard() {
    val activity = LocalActivity.current ?: return
    DisposableEffect(activity) {
        val window = activity.window
        val previousColorMode = window.colorMode
        val previousHdrHeadroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.desiredHdrHeadroom
        } else {
            0f
        }
        window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.desiredHdrHeadroom = 1.0f
        }
        onDispose {
            window.colorMode = previousColorMode
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                window.desiredHdrHeadroom = previousHdrHeadroom
            }
        }
    }
}

internal class VideoControls(val session: VideoPlaybackSession) {
    var visible by mutableStateOf(true)
    var menuOpen by mutableStateOf(false)
    var dragging by mutableStateOf(false)
    var locked by mutableStateOf(false)
    var fill by mutableStateOf(false)
    var landscape by mutableStateOf<Boolean?>(null)
    val busy: Boolean get() = menuOpen || dragging
}
