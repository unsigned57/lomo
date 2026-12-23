package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class SettingsTypographyPercentFormatterTest : AppFunSpec() {
    init {
        test("integer scale formats as exact percent") {
            (formatTypographyScalePercent(1.0f)) shouldBe ("100%")
        }

        test("value slightly below tick rounds to nearest percent") {
            (formatTypographyScalePercent(1.0999998f)) shouldBe ("110%")
        }

        test("value slightly above tick rounds to nearest percent") {
            (formatTypographyScalePercent(1.1000001f)) shouldBe ("110%")
        }

        test("range minimum formats as fifty percent") {
            (formatTypographyScalePercent(0.5f)) shouldBe ("50%")
        }

        test("range maximum formats as three hundred percent") {
            (formatTypographyScalePercent(3.0f)) shouldBe ("300%")
        }
    }
}
