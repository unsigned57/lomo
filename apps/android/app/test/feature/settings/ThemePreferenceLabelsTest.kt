package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.ThemeMode
import io.kotest.matchers.shouldBe

class ThemePreferenceLabelsTest : AppFunSpec() {
    init {
        val labels =
            mapOf(
                ThemeMode.SYSTEM to "跟随系统",
                ThemeMode.LIGHT to "浅色模式",
                ThemeMode.DARK to "深色模式",
            )
        val pureBlackSystem = "跟随系统（纯黑）"
        val pureBlackDark = "深色模式（纯黑）"

        test("resolves pure black label when theme is SYSTEM and pureBlackDark is enabled") {
            resolveThemeModeSummaryLabel(
                themeMode = ThemeMode.SYSTEM,
                pureBlackDark = true,
                themeModeLabels = labels,
                pureBlackSystemLabel = pureBlackSystem,
                pureBlackDarkLabel = pureBlackDark,
            ) shouldBe pureBlackSystem
        }

        test("resolves pure black label when theme is DARK and pureBlackDark is enabled") {
            resolveThemeModeSummaryLabel(
                themeMode = ThemeMode.DARK,
                pureBlackDark = true,
                themeModeLabels = labels,
                pureBlackSystemLabel = pureBlackSystem,
                pureBlackDarkLabel = pureBlackDark,
            ) shouldBe pureBlackDark
        }

        test("resolves normal light label when theme is LIGHT even if pureBlackDark is enabled") {
            resolveThemeModeSummaryLabel(
                themeMode = ThemeMode.LIGHT,
                pureBlackDark = true,
                themeModeLabels = labels,
                pureBlackSystemLabel = pureBlackSystem,
                pureBlackDarkLabel = pureBlackDark,
            ) shouldBe "浅色模式"
        }

        test("resolves default label when pureBlackDark is disabled") {
            resolveThemeModeSummaryLabel(
                themeMode = ThemeMode.SYSTEM,
                pureBlackDark = false,
                themeModeLabels = labels,
                pureBlackSystemLabel = pureBlackSystem,
                pureBlackDarkLabel = pureBlackDark,
            ) shouldBe "跟随系统"

            resolveThemeModeSummaryLabel(
                themeMode = ThemeMode.DARK,
                pureBlackDark = false,
                themeModeLabels = labels,
                pureBlackSystemLabel = pureBlackSystem,
                pureBlackDarkLabel = pureBlackDark,
            ) shouldBe "深色模式"
        }
    }
}
