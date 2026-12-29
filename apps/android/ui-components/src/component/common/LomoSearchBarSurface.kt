package com.lomo.ui.component.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lomo.ui.theme.AppShapes

@Composable
fun LomoSearchBarSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = AppShapes.Full,
        color = ElevatedCapsuleTokens.searchContainerColor(colors),
        tonalElevation = 6.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, ElevatedCapsuleTokens.outline(colors)),
        content = content,
    )
}
