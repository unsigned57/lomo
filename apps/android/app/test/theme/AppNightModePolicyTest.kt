package com.lomo.app.theme

import android.app.UiModeManager
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.ThemeMode
import io.kotest.matchers.shouldBe

class AppNightModePolicyTest : AppFunSpec() {
    init {
        test("system mode clears previous explicit platform override") {
            (resolvePlatformNightMode(themeMode = ThemeMode.SYSTEM)) shouldBe (UiModeManager.MODE_NIGHT_AUTO)
        }

        test("explicit theme modes keep explicit platform values") {
            (resolvePlatformNightMode(themeMode = ThemeMode.LIGHT)) shouldBe (UiModeManager.MODE_NIGHT_NO)
            (resolvePlatformNightMode(themeMode = ThemeMode.DARK)) shouldBe (UiModeManager.MODE_NIGHT_YES)
        }
    }
}
