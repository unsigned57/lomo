package com.lomo.ui.component.common

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.AppSpacing

internal object SkeletonTokens {
    val LineShape = AppShapes.ExtraSmall
    val ActionShape = AppShapes.Medium
    val ItemContentPadding = AppSpacing.Medium
    val ItemVerticalSpacing = AppSpacing.MediumSmall
    val HeaderSpacing = AppSpacing.Small
    val FooterTopPadding = AppSpacing.Small
    val FooterSpacing = AppSpacing.Medium

    private const val ShimmerHighlightAlpha = 0.6f

    fun shimmerHighlightColor(colorScheme: ColorScheme): Color =
        colorScheme.surfaceContainerHighest.copy(alpha = ShimmerHighlightAlpha)
}

internal object EmptyStateTokens {
    val ContentPadding = AppSpacing.ExtraLarge

    /** Tonal MaterialShapes container that frames the empty-state icon. */
    val IconContainerSize = 96.dp
    val IconSize = 40.dp
    val TitleTopPadding = AppSpacing.Large
    val DescriptionTopPadding = AppSpacing.Small
    val ActionSpacing = AppSpacing.Medium
}

internal object DraggableScrollbarTokens {
    const val FadeOutDelayMillis = 1200L
    val TrackPadding = 2.dp
    val EndPadding = AppSpacing.Small
    val IdleWidth = AppSpacing.ExtraSmall
    val DragWidth = AppSpacing.MediumSmall
    val TouchTargetWidth = AppSpacing.ExtraLarge
    val ThumbHeight = 36.dp

    const val IdleAlpha = 0.12f
    const val ActiveAlpha = 0.25f
    const val DragAlpha = 0.55f
}

internal object ElevatedCapsuleTokens {
    private const val OutlineAlpha = 0.35f
    private const val SearchContainerAlpha = 0.96f

    fun searchContainerColor(scheme: ColorScheme): Color =
        scheme.surfaceContainerHigh.copy(alpha = SearchContainerAlpha)

    fun outline(scheme: ColorScheme): Color = scheme.outlineVariant.copy(alpha = OutlineAlpha)
}
