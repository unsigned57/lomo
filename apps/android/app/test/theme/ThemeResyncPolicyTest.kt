package com.lomo.app.theme

import android.content.res.Configuration
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.ThemeMode
import io.kotest.matchers.shouldBe

class ThemeResyncPolicyTest : AppFunSpec() {
    init {
        test("system mode follows real night transitions and ignores duplicates or missing information") {
            val day = Configuration.UI_MODE_NIGHT_NO
            val night = Configuration.UI_MODE_NIGHT_YES
            val unknown = Configuration.UI_MODE_NIGHT_UNDEFINED
            ThemeResyncPolicy.shouldResyncOnConfigurationChange(ThemeMode.SYSTEM, day, night) shouldBe true
            ThemeResyncPolicy.shouldResyncOnConfigurationChange(ThemeMode.SYSTEM, night, day) shouldBe true
            ThemeResyncPolicy.shouldResyncOnConfigurationChange(ThemeMode.SYSTEM, night, night) shouldBe false
            ThemeResyncPolicy.shouldResyncOnConfigurationChange(ThemeMode.SYSTEM, day, unknown) shouldBe false
        }

        test("manual themes stay fixed when the device switches to night mode") {
            for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
                ThemeResyncPolicy.shouldResyncOnConfigurationChange(
                    mode,
                    Configuration.UI_MODE_NIGHT_NO,
                    Configuration.UI_MODE_NIGHT_YES,
                ) shouldBe false
            }
        }
    }
}
