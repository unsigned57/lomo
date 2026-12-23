package com.lomo.ui.component.stats

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import java.util.Locale

class PeriodReportTest : UiComponentsFunSpec() {
    init {
        test("given counts and locale when formatting daily average then the rounded value is localized") {
            formatPeriodDailyAverage(4, 3, Locale.US) shouldBe "1.3"
            formatPeriodDailyAverage(3, 2, Locale.FRANCE) shouldBe "1,5"
            formatPeriodDailyAverage(0, 7, Locale.US) shouldBe "0.0"
            formatPeriodDailyAverage(5, 0, Locale.US) shouldBe "0.0"
        }
    }
}
