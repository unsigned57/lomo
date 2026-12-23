package com.lomo.ui.icon

import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.material_symbols_rounded
import dev.tclement.fonticons.ExperimentalFontIconsApi
import dev.tclement.fonticons.FontIcon
import dev.tclement.fonticons.VariableIconFont
import dev.tclement.fonticons.rememberVariableIconFont

object LomoIconDefaults {
    val OutlinedWeight: FontWeight = FontWeight(350)
    val FilledWeight: FontWeight = FontWeight.Normal

    val SupportedWeights: Array<FontWeight> =
        arrayOf(
            FontWeight(300),
            FontWeight(350),
            FontWeight.Normal,
            FontWeight.Medium,
            FontWeight.SemiBold,
            FontWeight.Bold,
        )

    const val VARIATION_FILL_OUTLINED = 0f
    const val VARIATION_FILL_FILLED = 1f
    const val VARIATION_GRADE_DEFAULT = 0f
}

@Immutable
class LomoIconFontSet(val outlined: VariableIconFont, val filled: VariableIconFont)

val LocalLomoIconFontSet = staticCompositionLocalOf<LomoIconFontSet?> { null }

@OptIn(ExperimentalFontIconsApi::class)
@Composable
fun rememberLomoIconFontSet(): LomoIconFontSet {
    val outlined = rememberIconFont(LomoIconDefaults.VARIATION_FILL_OUTLINED)
    val filled = rememberIconFont(LomoIconDefaults.VARIATION_FILL_FILLED)
    return remember(outlined, filled) { LomoIconFontSet(outlined, filled) }
}

@OptIn(ExperimentalFontIconsApi::class)
@Composable
private fun rememberIconFont(fill: Float) = rememberVariableIconFont(
    fontResource = Res.font.material_symbols_rounded,
    weights = LomoIconDefaults.SupportedWeights,
    fontVariationSettings = FontVariation.Settings(
        FontVariation.Setting("FILL", fill),
        FontVariation.Setting("GRAD", LomoIconDefaults.VARIATION_GRADE_DEFAULT),
    ),
)

/**
 * Renders a [LomoIcons] using Google Material Symbols Rounded variable font axes.
 */
@Composable
fun LomoIcon(
    icon: LomoIcons,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    weight: FontWeight? = null,
) {
    val fontSet = LocalLomoIconFontSet.current ?: rememberLomoIconFontSet()
    val targetFont = if (icon.filled) fontSet.filled else fontSet.outlined
    val resolvedWeight =
        weight ?: if (icon.filled) LomoIconDefaults.FilledWeight else LomoIconDefaults.OutlinedWeight
    val shouldMirror = icon.autoMirror && LocalLayoutDirection.current == LayoutDirection.Rtl
    val resolvedModifier =
        if (shouldMirror) {
            modifier.scale(scaleX = -1f, scaleY = 1f)
        } else {
            modifier
        }

    FontIcon(
        iconName = icon.glyphName,
        contentDescription = contentDescription,
        modifier = resolvedModifier,
        tint = tint,
        weight = resolvedWeight,
        iconFont = targetFont,
    )
}
