package com.lomo.app.feature.preferences

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeCustomFontStore
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.domain.model.PreferenceDefaults
import com.lomo.domain.model.ThemeMode
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class AppPreferencesStateTest : AppFunSpec() {
    private val appConfigRepository = FakeAppConfigRepository()

    init {
        test("observeAppPreferences combines settings into single state") {
            runTest {
                appConfigRepository.setThemeModeNow(ThemeMode.DARK)
                val thresholds = CalendarHeatmapThresholds.of(level1Max = 2, level2Max = 5, level3Max = 9)
                appConfigRepository.setCalendarHeatmapThresholds(thresholds)
                appConfigRepository.setHapticFeedbackEnabled(false)
                appConfigRepository.setShowInputHintsEnabled(true)
                appConfigRepository.setDoubleTapEditEnabled(false)
                appConfigRepository.setFreeTextCopyEnabled(true)
                appConfigRepository.setQuickSaveOnBackEnabled(false)
                appConfigRepository.setScrollbarEnabled(true)
                appConfigRepository.setShareCardShowTime(true)
                appConfigRepository.setShareCardShowBrand(false)
                appConfigRepository.setShareCardSignatureText("Shared via Lomo")
                appConfigRepository.setFontSizeScale(PreferenceDefaults.TYPOGRAPHY_FONT_SIZE_SCALE)
                appConfigRepository.setLineHeightScale(PreferenceDefaults.TYPOGRAPHY_LINE_HEIGHT_SCALE)
                appConfigRepository.setLetterSpacingScale(PreferenceDefaults.TYPOGRAPHY_LETTER_SPACING_SCALE)
                appConfigRepository.setParagraphSpacingScale(PreferenceDefaults.TYPOGRAPHY_PARAGRAPH_SPACING_SCALE)
                appConfigRepository.setAutoOpenInputOnForegroundEnabled(true)
                appConfigRepository.updateInputToolbarToolOrder(listOf("backfill", "camera"))

                val state = appConfigRepository.observeAppPreferences(
                    com.lomo.app.testing.fakes.testCustomFontHost(FakeCustomFontStore()),
                ).first()

                state.themeMode shouldBe ThemeMode.DARK
                state.calendarHeatmapThresholds shouldBe thresholds
                state.hapticFeedbackEnabled shouldBe false
                state.showInputHints shouldBe true
                state.doubleTapEditEnabled shouldBe false
                state.freeTextCopyEnabled shouldBe true
                state.autoOpenInputOnForeground shouldBe true
                state.inputToolbarToolOrder shouldBe listOf("backfill", "camera")
                state.quickSaveOnBackEnabled shouldBe false
                state.scrollbarEnabled shouldBe true
                state.shareCardShowTime shouldBe true
                state.shareCardShowBrand shouldBe false
                state.shareCardSignatureText shouldBe "Shared via Lomo"
                state.typographyFontSizeScale shouldBe PreferenceDefaults.TYPOGRAPHY_FONT_SIZE_SCALE
                state.typographyLineHeightScale shouldBe PreferenceDefaults.TYPOGRAPHY_LINE_HEIGHT_SCALE
                state.typographyLetterSpacingScale shouldBe PreferenceDefaults.TYPOGRAPHY_LETTER_SPACING_SCALE
                state.typographyParagraphSpacingScale shouldBe PreferenceDefaults.TYPOGRAPHY_PARAGRAPH_SPACING_SCALE
            }
        }
    }
}
