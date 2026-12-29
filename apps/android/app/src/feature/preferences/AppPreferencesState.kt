package com.lomo.app.feature.preferences

import androidx.compose.ui.text.font.FontFamily
import com.lomo.domain.model.AppPreferenceSnapshot
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.ContrastLevel
import com.lomo.domain.model.FontPreference
import com.lomo.domain.model.QuickBallConfig
import com.lomo.domain.model.ThemeMode
import com.lomo.domain.repository.AppPreferencesSnapshotRepository
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/*
 * Aggregated UI preferences consumed by multiple screens.
 */
/** Whether the persisted custom-font selection currently resolves to usable font bytes. */
enum class CustomFontStatus {
    /** The user picked the system font. */
    NONE_SELECTED,

    /** The selected custom font resolves and is loaded. */
    READY,

    /** A custom font is selected but its file is missing or unusable — explicit problem state. */
    MISSING,
}

data class AppPreferencesState(
    val themeMode: ThemeMode,
    val pureBlackDark: Boolean = com.lomo.domain.model.PreferenceDefaults.PURE_BLACK_DARK,
    val calendarHeatmapThresholds: CalendarHeatmapThresholds,
    val colorSource: ColorSource,
    val contrastLevel: ContrastLevel,
    val fontPreference: FontPreference,
    val customFontFamily: FontFamily,
    val customFontStatus: CustomFontStatus,
    val hapticFeedbackEnabled: Boolean,
    val showInputHints: Boolean,
    val doubleTapEditEnabled: Boolean,
    val freeTextCopyEnabled: Boolean,
    val autoOpenInputOnForeground: Boolean,
    val inputToolbarToolOrder: ImmutableList<String>,
    val quickSaveOnBackEnabled: Boolean,
    val scrollbarEnabled: Boolean,
    val quickBallConfig: QuickBallConfig = QuickBallConfig.defaults(),
    val shareCardShowTime: Boolean,
    val shareCardShowBrand: Boolean,
    val shareCardSignatureText: String,
    val typographyFontSizeScale: Float,
    val typographyLineHeightScale: Float,
    val typographyLetterSpacingScale: Float,
    val typographyParagraphSpacingScale: Float,
    val isHydrated: Boolean = true,
) {
    companion object {
        fun defaults(): AppPreferencesState = AppPreferenceSnapshot
            .defaults()
            .toAppPreferencesState(null, isHydrated = false)
    }
}

fun AppPreferencesSnapshotRepository.observeAppPreferences(customFontHost: CustomFontHost): Flow<AppPreferencesState> =
    observeAppPreferenceSnapshot().map { snapshot ->
        val selected = snapshot.fontPreference as? FontPreference.UserImported
        val family = selected?.let { customFontHost.familyOrNull(it) }
        snapshot.toAppPreferencesState(family)
    }

private fun AppPreferenceSnapshot.toAppPreferencesState(
    family: FontFamily?,
    isHydrated: Boolean = true,
): AppPreferencesState = AppPreferencesState(
    themeMode = themeMode,
    pureBlackDark = pureBlackDark,
    calendarHeatmapThresholds = calendarHeatmapThresholds,
    colorSource = colorSource,
    contrastLevel = contrastLevel,
    fontPreference = fontPreference,
    customFontFamily = family ?: FontFamily.SansSerif,
    customFontStatus =
    when {
        fontPreference !is FontPreference.UserImported -> CustomFontStatus.NONE_SELECTED
        family == null -> CustomFontStatus.MISSING
        else -> CustomFontStatus.READY
    },
    hapticFeedbackEnabled = hapticFeedbackEnabled,
    showInputHints = showInputHints,
    doubleTapEditEnabled = doubleTapEditEnabled,
    freeTextCopyEnabled = freeTextCopyEnabled,
    autoOpenInputOnForeground = autoOpenInputOnForeground,
    inputToolbarToolOrder = inputToolbarToolOrder.toImmutableList(),
    quickSaveOnBackEnabled = quickSaveOnBackEnabled,
    scrollbarEnabled = scrollbarEnabled,
    quickBallConfig = quickBallConfig,
    shareCardShowTime = shareCardShowTime,
    shareCardShowBrand = shareCardShowBrand,
    shareCardSignatureText = shareCardSignatureText,
    typographyFontSizeScale = typographyFontSizeScale,
    typographyLineHeightScale = typographyLineHeightScale,
    typographyLetterSpacingScale = typographyLetterSpacingScale,
    typographyParagraphSpacingScale = typographyParagraphSpacingScale,
    isHydrated = isHydrated,
)
