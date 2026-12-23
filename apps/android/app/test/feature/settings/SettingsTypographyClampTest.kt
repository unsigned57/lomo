package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class SettingsTypographyClampTest : AppFunSpec() {
    init {
        test("value below minimum coerces to minimum") {
            (clampTypographyScale(0.4f)) shouldBe (0.5f)
        }

        test("value at minimum returns minimum") {
            (clampTypographyScale(0.5f)) shouldBe (0.5f)
        }

        test("value above maximum coerces to maximum") {
            (clampTypographyScale(3.5f)) shouldBe (3.0f)
        }

        test("value at maximum returns maximum") {
            (clampTypographyScale(3.0f)) shouldBe (3.0f)
        }

        test("value within range is preserved without rounding") {
            (clampTypographyScale(1.234f)) shouldBe (1.234f)
        }

        test("value just below minimum due to float drift coerces to minimum") {
            (clampTypographyScale(0.49999997f)) shouldBe (0.5f)
        }
    }
}
