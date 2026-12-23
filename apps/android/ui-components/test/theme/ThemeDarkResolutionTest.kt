package com.lomo.ui.theme

import android.content.res.Configuration
import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class ThemeDarkResolutionTest : UiComponentsFunSpec() {
    init {
        test("system theme prefers current ui mode over stale fallback") {
            (
                resolveDarkTheme(
                    themeMode = ThemeMode.SYSTEM,
                    currentUiMode = Configuration.UI_MODE_NIGHT_YES,
                    systemDarkTheme = false,
                )
                ) shouldBe true
            (
                resolveDarkTheme(
                    themeMode = ThemeMode.SYSTEM,
                    currentUiMode = Configuration.UI_MODE_NIGHT_NO,
                    systemDarkTheme = true,
                )
                ) shouldBe false
        }
    }

    init {
        test("system theme falls back when ui mode is undefined") {
            (
                resolveDarkTheme(
                    themeMode = ThemeMode.SYSTEM,
                    currentUiMode = Configuration.UI_MODE_NIGHT_UNDEFINED,
                    systemDarkTheme = true,
                )
                ) shouldBe true
        }
    }

    init {
        test("explicit themes ignore current ui mode") {
            (
                resolveDarkTheme(
                    themeMode = ThemeMode.LIGHT,
                    currentUiMode = Configuration.UI_MODE_NIGHT_YES,
                    systemDarkTheme = true,
                )
                ) shouldBe false
            (
                resolveDarkTheme(
                    themeMode = ThemeMode.DARK,
                    currentUiMode = Configuration.UI_MODE_NIGHT_NO,
                    systemDarkTheme = false,
                )
                ) shouldBe true
        }
    }
}
