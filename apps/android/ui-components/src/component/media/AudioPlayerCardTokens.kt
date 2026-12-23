package com.lomo.ui.component.media

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing

internal object AudioPlayerCardTokens {
    val ContainerMinHeight = 58.dp
    val ContainerShape = AppShapes.Large
    val ContentHorizontalPadding = AppSpacing.MediumSmall
    val ContentVerticalPadding = AppSpacing.Small
    val ControlButtonSize = 44.dp
    val ControlContainerSize = 36.dp
    val ControlContainerShape = AppShapes.Full
    val ControlIconSize = 20.dp
    val SecondaryButtonSize = 34.dp
    val SecondaryIconSize = 18.dp
    val ContentSpacing = AppSpacing.Small
    val ProgressTouchHeight = 32.dp
    val ProgressHeight = 16.dp
    val ProgressWavelength = 26.dp
    val ProgressWaveSpeed = 16.dp
    val TimestampMinWidth = 78.dp
    val SpeedChipHorizontalPadding = 10.dp
    val SpeedChipVerticalPadding = 4.dp

    val MiniBarShape = AppShapes.ExtraLarge
    val MiniBarElevation = 6.dp
    val MiniBarHorizontalInset = AppSpacing.Medium
    val MiniBarBottomInset = AppSpacing.MediumSmall
    val MiniBarProgressHeight = 3.dp

    private const val ContainerAlpha = 0.45f
    private const val ActiveContainerAlpha = 0.68f
    private const val ActiveTrackAlpha = 0.24f
    private const val InactiveTrackAlpha = 0.28f

    fun containerColor(colorScheme: ColorScheme, active: Boolean): Color =
        colorScheme.secondaryContainer.copy(alpha = if (active) ActiveContainerAlpha else ContainerAlpha)

    fun progressTrackColor(colorScheme: ColorScheme, active: Boolean): Color = if (active) {
        colorScheme.onSecondaryContainer.copy(alpha = ActiveTrackAlpha)
    } else {
        colorScheme.outlineVariant.copy(alpha = InactiveTrackAlpha)
    }
}
