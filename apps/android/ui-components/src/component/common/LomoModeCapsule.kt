package com.lomo.ui.component.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonShapes
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppShapes
import com.lomo.ui.theme.LocalLomoMotion

@Composable
fun LomoModeCapsule(
    modifier: Modifier = Modifier,
    appearanceFraction: () -> Float = { 1f },
    content: @Composable () -> Unit,
) {
    Surface(
        shape = AppShapes.Full,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        shadowElevation = 0.dp,
        border =
        BorderStroke(
            width = 1.dp,
            color = ElevatedCapsuleTokens.outline(MaterialTheme.colorScheme),
        ),
        modifier =
        modifier
            .graphicsLayer {
                val fraction = appearanceFraction()
                val opacity = fraction.coerceIn(0f, 1f)
                shadowElevation = 8.dp.toPx() * opacity
                shape = AppShapes.Full
                alpha = opacity
                compositingStrategy = CompositingStrategy.ModulateAlpha
                scaleX = CAPSULE_ENTER_SCALE + (1f - CAPSULE_ENTER_SCALE) * fraction
                scaleY = scaleX
            }
            .selectableGroup(),
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LomoModeOption(
    selected: Boolean,
    icon: LomoIcons,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val componentMotion = LocalLomoMotion.current.component
    val containerColor by animateColorAsState(
        targetValue =
        if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            Color.Transparent
        },
        animationSpec = componentMotion.fastEffectsSpec(),
        label = "SearchModeSegmentContainer",
    )
    val contentColor by animateColorAsState(
        targetValue =
        if (selected) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = componentMotion.fastEffectsSpec(),
        label = "SearchModeSegmentContent",
    )

    LomoFilledTonalButton(
        onClick = onClick,
        shapes = ButtonShapes(AppShapes.Full, AppShapes.Full),
        colors =
        ButtonDefaults.filledTonalButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        modifier = modifier.lomoCompactInteractiveHeight(34.dp).semantics { this.selected = selected },
    ) {
        LomoIcon(
            icon = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

private const val CAPSULE_ENTER_SCALE = 0.8f
