package com.lomo.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowCompat
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.ContrastLevel
import com.lomo.ui.icon.LocalLomoIconFontSet
import com.lomo.ui.icon.LomoIconDefaults
import com.lomo.ui.icon.rememberLomoIconFontSet
import dev.tclement.fonticons.LocalIconFont
import dev.tclement.fonticons.LocalIconTintProvider
import dev.tclement.fonticons.LocalIconWeight

private const val FONT_WEIGHT_ADJUSTMENT_FALLBACK = 0

internal fun shouldAnimateThemeColorTransition(
    themeMode: ThemeMode,
    previousDarkTheme: Boolean?,
    currentDarkTheme: Boolean,
): Boolean = when {
    previousDarkTheme == null -> true
    themeMode != ThemeMode.SYSTEM -> true
    previousDarkTheme == currentDarkTheme -> true
    else -> false
}

@Composable
fun LomoTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    colorSource: ColorSource = ColorSource.default(),
    contrastLevel: ContrastLevel = ContrastLevel.default(),
    pureBlackDark: Boolean = false,
    fontFamily: FontFamily = FontFamily.SansSerif,
    typographyScales: TypographyScales = TypographyScales(),
    currentUiMode: Int? = null,
    isPreferencesHydrated: Boolean = true,
    content: @Composable () -> Unit,
) {
    LomoThemeContainer(
        themeMode = themeMode,
        colorSource = colorSource,
        contrastLevel = contrastLevel,
        pureBlackDark = pureBlackDark,
        fontFamily = fontFamily,
        typographyScales = typographyScales,
        currentUiMode = currentUiMode,
        animateColors = true,
        isPreferencesHydrated = isPreferencesHydrated,
        applyWindowBars = true,
        content = content,
    )
}

@Composable
fun LomoStaticTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    colorSource: ColorSource = ColorSource.default(),
    contrastLevel: ContrastLevel = ContrastLevel.default(),
    pureBlackDark: Boolean = false,
    fontFamily: FontFamily = FontFamily.SansSerif,
    typographyScales: TypographyScales = TypographyScales(),
    currentUiMode: Int? = null,
    content: @Composable () -> Unit,
) {
    LomoThemeContainer(
        themeMode = themeMode,
        colorSource = colorSource,
        contrastLevel = contrastLevel,
        pureBlackDark = pureBlackDark,
        fontFamily = fontFamily,
        typographyScales = typographyScales,
        currentUiMode = currentUiMode,
        animateColors = false,
        isPreferencesHydrated = false,
        applyWindowBars = false,
        content = content,
    )
}

@Composable
private fun LomoThemeContainer(
    themeMode: ThemeMode,
    colorSource: ColorSource,
    contrastLevel: ContrastLevel,
    pureBlackDark: Boolean,
    fontFamily: FontFamily,
    typographyScales: TypographyScales,
    currentUiMode: Int?,
    animateColors: Boolean,
    isPreferencesHydrated: Boolean,
    applyWindowBars: Boolean,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val darkTheme = resolveDarkTheme(themeMode, currentUiMode, isSystemInDarkTheme())

    val targetColorScheme =
        remember(context, colorSource, darkTheme, contrastLevel, pureBlackDark) {
            resolveLomoColorScheme(context, colorSource, darkTheme, contrastLevel)
                .withPureBlackSurfaces(isDark = darkTheme, enabled = pureBlackDark)
        }

    val lomoMotion = rememberLomoMotion()
    val colorScheme =
        if (animateColors && isPreferencesHydrated) {
            rememberAnimatedScheme(
                target = targetColorScheme,
                themeMode = themeMode,
                darkTheme = darkTheme,
                animationSpec = lomoMotion.component.defaultEffectsSpec(),
            )
        } else {
            targetColorScheme
        }
    val configuration = LocalConfiguration.current
    val systemFontWeightAdjustment =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            configuration.fontWeightAdjustment
        } else {
            FONT_WEIGHT_ADJUSTMENT_FALLBACK
        }
    val typography =
        remember(systemFontWeightAdjustment, fontFamily) {
            buildAppTypography(fontFamily).withSystemFontWeightAdjustment(systemFontWeightAdjustment)
        }

    if (applyWindowBars) {
        val view = LocalView.current
        if (!view.isInEditMode) {
            val activity = remember(view) { view.context.findActivity() }
            LaunchedEffect(activity, view, darkTheme) {
                activity?.window?.let { window ->
                    val controller = WindowCompat.getInsetsController(window, view)
                    controller.isAppearanceLightStatusBars = !darkTheme
                    controller.isAppearanceLightNavigationBars = !darkTheme
                }
            }
        }
    }

    val iconFontSet = rememberLomoIconFontSet()
    val textSelectionColors = remember(colorScheme) { memoTextSelectionColors(colorScheme) }

    // Apply the expressive motion scheme globally so that composables such as ModalBottomSheet
    // (memo menu) inherit the scheme directly and avoid a costly nested MaterialTheme on first use.
    CompositionLocalProvider(
        LocalTextSelectionColors provides textSelectionColors,
        LocalLomoMotion provides lomoMotion,
        LocalLomoIconFontSet provides iconFontSet,
        LocalIconFont provides iconFontSet.outlined,
        LocalIconTintProvider provides LocalContentColor,
        LocalIconWeight provides LomoIconDefaults.OutlinedWeight,
    ) {
        ProvideTypographyScales(typographyScales) {
            @OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
            MaterialExpressiveTheme(
                colorScheme = colorScheme,
                typography = typography,
                shapes = Shapes,
                motionScheme = lomoMotion.component,
                content = content,
            )
        }
    }
}

@Composable
fun LomoTheme(
    themeMode: String,
    colorSource: ColorSource = ColorSource.default(),
    contrastLevel: ContrastLevel = ContrastLevel.default(),
    pureBlackDark: Boolean = false,
    fontFamily: FontFamily = FontFamily.SansSerif,
    typographyScales: TypographyScales = TypographyScales(),
    currentUiMode: Int? = null,
    isPreferencesHydrated: Boolean = true,
    content: @Composable () -> Unit,
) {
    LomoTheme(
        themeMode = ThemeMode.fromStorageValue(themeMode),
        colorSource = colorSource,
        contrastLevel = contrastLevel,
        pureBlackDark = pureBlackDark,
        fontFamily = fontFamily,
        typographyScales = typographyScales,
        currentUiMode = currentUiMode,
        isPreferencesHydrated = isPreferencesHydrated,
        content = content,
    )
}

/** The first hydrated scheme is already the displayed value. Palette changes share one
 * animation clock and an interrupted change continues from the last displayed colors.
 */
@Composable
private fun rememberAnimatedScheme(
    target: ColorScheme,
    themeMode: ThemeMode,
    darkTheme: Boolean,
    animationSpec: AnimationSpec<Float>,
): ColorScheme {
    var displayed by remember { mutableStateOf(target) }
    var previousDarkTheme by remember(themeMode) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(target, themeMode, darkTheme) {
        val transition = shouldAnimateThemeColorTransition(themeMode, previousDarkTheme, darkTheme)
        previousDarkTheme = darkTheme
        val from = displayed
        if (from != target && transition) {
            animate(0f, 1f, animationSpec = animationSpec) { fraction, _ ->
                displayed = blendScheme(from, target, fraction.coerceIn(0f, 1f))
            }
        }
        displayed = target
    }
    return displayed
}

private fun blendScheme(from: ColorScheme, to: ColorScheme, t: Float): ColorScheme = ColorScheme(
    primary = lerp(from.primary, to.primary, t),
    onPrimary = lerp(from.onPrimary, to.onPrimary, t),
    primaryContainer = lerp(from.primaryContainer, to.primaryContainer, t),
    onPrimaryContainer = lerp(from.onPrimaryContainer, to.onPrimaryContainer, t),
    inversePrimary = lerp(from.inversePrimary, to.inversePrimary, t),
    secondary = lerp(from.secondary, to.secondary, t),
    onSecondary = lerp(from.onSecondary, to.onSecondary, t),
    secondaryContainer = lerp(from.secondaryContainer, to.secondaryContainer, t),
    onSecondaryContainer = lerp(from.onSecondaryContainer, to.onSecondaryContainer, t),
    tertiary = lerp(from.tertiary, to.tertiary, t),
    onTertiary = lerp(from.onTertiary, to.onTertiary, t),
    tertiaryContainer = lerp(from.tertiaryContainer, to.tertiaryContainer, t),
    onTertiaryContainer = lerp(from.onTertiaryContainer, to.onTertiaryContainer, t),
    background = lerp(from.background, to.background, t),
    onBackground = lerp(from.onBackground, to.onBackground, t),
    surface = lerp(from.surface, to.surface, t),
    onSurface = lerp(from.onSurface, to.onSurface, t),
    surfaceVariant = lerp(from.surfaceVariant, to.surfaceVariant, t),
    onSurfaceVariant = lerp(from.onSurfaceVariant, to.onSurfaceVariant, t),
    surfaceTint = lerp(from.surfaceTint, to.surfaceTint, t),
    inverseSurface = lerp(from.inverseSurface, to.inverseSurface, t),
    inverseOnSurface = lerp(from.inverseOnSurface, to.inverseOnSurface, t),
    error = lerp(from.error, to.error, t),
    onError = lerp(from.onError, to.onError, t),
    errorContainer = lerp(from.errorContainer, to.errorContainer, t),
    onErrorContainer = lerp(from.onErrorContainer, to.onErrorContainer, t),
    outline = lerp(from.outline, to.outline, t),
    outlineVariant = lerp(from.outlineVariant, to.outlineVariant, t),
    scrim = lerp(from.scrim, to.scrim, t),
    surfaceBright = lerp(from.surfaceBright, to.surfaceBright, t),
    surfaceContainer = lerp(from.surfaceContainer, to.surfaceContainer, t),
    surfaceContainerHigh = lerp(from.surfaceContainerHigh, to.surfaceContainerHigh, t),
    surfaceContainerHighest = lerp(from.surfaceContainerHighest, to.surfaceContainerHighest, t),
    surfaceContainerLow = lerp(from.surfaceContainerLow, to.surfaceContainerLow, t),
    surfaceContainerLowest = lerp(from.surfaceContainerLowest, to.surfaceContainerLowest, t),
    surfaceDim = lerp(from.surfaceDim, to.surfaceDim, t),
    primaryFixed = lerp(from.primaryFixed, to.primaryFixed, t),
    primaryFixedDim = lerp(from.primaryFixedDim, to.primaryFixedDim, t),
    onPrimaryFixed = lerp(from.onPrimaryFixed, to.onPrimaryFixed, t),
    onPrimaryFixedVariant = lerp(from.onPrimaryFixedVariant, to.onPrimaryFixedVariant, t),
    secondaryFixed = lerp(from.secondaryFixed, to.secondaryFixed, t),
    secondaryFixedDim = lerp(from.secondaryFixedDim, to.secondaryFixedDim, t),
    onSecondaryFixed = lerp(from.onSecondaryFixed, to.onSecondaryFixed, t),
    onSecondaryFixedVariant = lerp(from.onSecondaryFixedVariant, to.onSecondaryFixedVariant, t),
    tertiaryFixed = lerp(from.tertiaryFixed, to.tertiaryFixed, t),
    tertiaryFixedDim = lerp(from.tertiaryFixedDim, to.tertiaryFixedDim, t),
    onTertiaryFixed = lerp(from.onTertiaryFixed, to.onTertiaryFixed, t),
    onTertiaryFixedVariant = lerp(from.onTertiaryFixedVariant, to.onTertiaryFixedVariant, t),
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
