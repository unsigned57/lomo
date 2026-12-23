package com.lomo.app.feature.statistics

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class StatisticsTimeDistributionLayoutPolicyTest : AppFunSpec() {
    init {
        test("phone and narrow tablet widths keep time charts stacked") {
            (resolveStatisticsTimeDistributionLayout(widthDp = 360)) shouldBe (StatisticsTimeDistributionLayout.Stacked)
            (resolveStatisticsTimeDistributionLayout(widthDp = 719)) shouldBe (StatisticsTimeDistributionLayout.Stacked)
        }

        test("tablet widths use balanced two column time charts") {
            (
                resolveStatisticsTimeDistributionLayout(
                    widthDp = 720,
                )
                ) shouldBe (StatisticsTimeDistributionLayout.TwoColumn)
            (
                resolveStatisticsTimeDistributionLayout(
                    widthDp = 840,
                )
                ) shouldBe (StatisticsTimeDistributionLayout.TwoColumn)
        }
    }
}
