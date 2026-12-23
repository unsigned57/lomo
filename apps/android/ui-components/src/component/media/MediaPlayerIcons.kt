package com.lomo.ui.component.media

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Player glyphs use standard vector paths in a 24-unit viewport. */
object MediaPlayerIcons {
    val Fullscreen: ImageVector by lazy {
        icon("Fullscreen") {
            outline(2.4f, "M8 3L3 3L3 8M8 21L3 21L3 16M16 3L21 3L21 8M16 21L21 21L21 16")
        }
    }

    val FullscreenExit: ImageVector by lazy {
        icon("FullscreenExit") {
            outline(2.4f, "M3 8L8 8L8 3M3 16L8 16L8 21M21 8L16 8L16 3M21 16L16 16L16 21")
        }
    }

    val VolumeUp: ImageVector by lazy {
        icon("VolumeUp") {
            fill(
                "M3 9v6h4l5 5V4L7 9H3ZM16.5 12c0 -1.77 -1.02 -3.29 -2.5 -4.03v8.05" +
                    "c1.48 -0.73 2.5 -2.25 2.5 -4.02ZM14 3.23v2.06c2.89 0.86 5 3.54 5 6.71" +
                    "s-2.11 5.85 -5 6.71v2.06c4.01 -0.91 7 -4.49 7 -8.77s-2.99 -7.86 -7 -8.77Z",
            )
        }
    }

    val VolumeOff: ImageVector by lazy {
        icon("VolumeOff") {
            fill(
                "M16.5 12c0 -1.77 -1.02 -3.29 -2.5 -4.03v2.21l2.45 2.45" +
                    "c0.03 -0.2 0.05 -0.41 0.05 -0.63ZM19 12c0 0.94 -0.2 1.82 -0.54 2.64l1.51 1.51" +
                    "C20.63 14.91 21 13.5 21 12c0 -4.28 -2.99 -7.86 -7 -8.77v2.06c2.89 0.86 5 3.54 5 6.71Z" +
                    "M4.27 3L3 4.27L7.73 9H3v6h4l5 5v-6.73l4.25 4.25c-0.67 0.52 -1.42 0.93 -2.25 1.18v2.06" +
                    "c1.38 -0.31 2.63 -0.95 3.69 -1.81L19.73 21L21 19.73l-9 -9L4.27 3ZM12 4L9.91 6.09" +
                    "L12 8.18V4Z",
            )
        }
    }

    val Replay10: ImageVector by lazy {
        icon("Replay10") {
            outline(2f, "M12 5A7 7 0 1 1 5.3 14M12 5L9 2.5M12 5L9 7.5")
            outline(1.6f, TEN)
        }
    }

    val Forward10: ImageVector by lazy {
        icon("Forward10") {
            outline(2f, "M12 5A7 7 0 1 0 18.7 14M12 5L15 2.5M12 5L15 7.5")
            outline(1.6f, TEN)
        }
    }

    val ScreenRotation: ImageVector by lazy {
        icon("ScreenRotation") {
            fill(
                "M16.48 2.52c3.27 1.55 5.61 4.72 5.97 8.48h1.5C23.44 4.84 18.29 0 12 0l-0.66 0.03" +
                    "l3.81 3.81l1.33 -1.32ZM10.23 1.75c-0.59 -0.59 -1.54 -0.59 -2.12 0L1.75 8.11" +
                    "c-0.59 0.59 -0.59 1.54 0 2.12l12.02 12.02c0.59 0.59 1.54 0.59 2.12 0l6.36 -6.36" +
                    "c0.59 -0.59 0.59 -1.54 0 -2.12L10.23 1.75ZM14.83 21.19L2.81 9.17l6.36 -6.36" +
                    "l12.02 12.02l-6.36 6.36ZM7.52 21.48C4.25 19.94 1.91 16.76 1.55 13H0.05" +
                    "C0.56 19.16 5.71 24 12 24l0.66 -0.03l-3.81 -3.81l-1.33 1.32Z",
            )
        }
    }

    val AspectRatioFit: ImageVector by lazy {
        icon("AspectRatioFit") {
            outline(2f, "M4 9V6H7M20 9V6H17M4 15V18H7M20 15V18H17M8 9H16V15H8Z")
        }
    }

    val AspectRatioFill: ImageVector by lazy {
        icon("AspectRatioFill") {
            outline(2f, "M3 8V5H6M21 8V5H18M3 16V19H6M21 16V19H18")
            fill("M6.5 8H17.5V16H6.5Z")
        }
    }

    val FastForward: ImageVector by lazy {
        icon("FastForward") {
            fill("M4 18l8.5 -6L4 6v12ZM13 6v12l8.5 -6L13 6Z")
        }
    }

    private const val TEN =
        "M10 10.5V15M13.5 10.5C12.6 10.5 12.2 11.4 12.2 12.75C12.2 14.1 12.6 15 13.5 15" +
            "C14.4 15 14.8 14.1 14.8 12.75C14.8 11.4 14.4 10.5 13.5 10.5Z"

    private fun ImageVector.Builder.fill(path: String) {
        addPath(pathData = PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.Black))
    }

    private fun ImageVector.Builder.outline(width: Float, path: String) {
        addPath(
            pathData = PathParser().parsePathString(path).toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()
}
