package com.lomo.app.presentation.markdown

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lomo.app.media.VideoPlaybackSession
import org.koin.compose.koinInject

@Composable
internal fun FullscreenVideoPlayerHost() {
    val session = koinInject<VideoPlaybackSession>()
    val state by session.state.collectAsStateWithLifecycle()
    val video = state.active?.takeIf { it.fullscreen } ?: return
    BackHandler { session.setFullscreen(false) }
    VideoCanvas(session, video, state, Modifier.fillMaxSize())
}

@Composable
internal fun FullscreenImmersiveEffect(landscape: Boolean) {
    val activity = LocalActivity.current ?: return
    val view = LocalView.current
    DisposableEffect(activity, view) {
        val window = activity.window
        val controller = WindowCompat.getInsetsController(window, view)
        val bars = WindowInsetsCompat.Type.systemBars()
        val insets = ViewCompat.getRootWindowInsets(view)
        val previousBehavior = controller.systemBarsBehavior
        val previousOrientation = activity.requestedOrientation
        val previousBrightness = window.attributes.screenBrightness
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(bars)
        onDispose {
            controller.systemBarsBehavior = previousBehavior
            if (insets == null || insets.isVisible(WindowInsetsCompat.Type.statusBars())) {
                controller.show(WindowInsetsCompat.Type.statusBars())
            }
            if (insets == null || insets.isVisible(WindowInsetsCompat.Type.navigationBars())) {
                controller.show(WindowInsetsCompat.Type.navigationBars())
            }
            window.attributes = window.attributes.apply { screenBrightness = previousBrightness }
            activity.requestedOrientation = previousOrientation
        }
    }
    LaunchedEffect(activity, landscape) {
        activity.requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }
}
