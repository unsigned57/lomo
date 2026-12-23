package com.lomo.ui.theme

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class ThemeAnimationPolicyTest : UiComponentsFunSpec() {
    init {
        test("system theme disables animation when dark mode flips") {
            (
                shouldAnimateThemeColorTransition(
                    themeMode = ThemeMode.SYSTEM,
                    previousDarkTheme = false,
                    currentDarkTheme = true,
                )
                ) shouldBe false
            (
                shouldAnimateThemeColorTransition(
                    themeMode = ThemeMode.SYSTEM,
                    previousDarkTheme = true,
                    currentDarkTheme = false,
                )
                ) shouldBe false
        }
    }

    init {
        test("system theme keeps animation for steady-state recomposition") {
            (
                shouldAnimateThemeColorTransition(
                    themeMode = ThemeMode.SYSTEM,
                    previousDarkTheme = true,
                    currentDarkTheme = true,
                )
                ) shouldBe true
        }
    }

    init {
        test("explicit themes keep animated transitions") {
            (
                shouldAnimateThemeColorTransition(
                    themeMode = ThemeMode.DARK,
                    previousDarkTheme = false,
                    currentDarkTheme = true,
                )
                ) shouldBe true
            (
                shouldAnimateThemeColorTransition(
                    themeMode = ThemeMode.LIGHT,
                    previousDarkTheme = true,
                    currentDarkTheme = false,
                )
                ) shouldBe true
        }
    }

    init {
        test("initial composition keeps animation enabled") {
            (
                shouldAnimateThemeColorTransition(
                    themeMode = ThemeMode.SYSTEM,
                    previousDarkTheme = null,
                    currentDarkTheme = true,
                )
                ) shouldBe true
        }
    }
}
