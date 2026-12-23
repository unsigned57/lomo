package com.lomo.ui.component.stats

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class CalendarHeatmapMonthLabelPolicyTest : UiComponentsFunSpec() {
    init {
        test("first visible month includes year when dataset starts mid year") {
            val labels =
                buildMonthLabels(
                    startDay = LocalDate.of(2025, 5, 5),
                    totalWeeks = 10,
                )

            labels shouldBe
                listOf(
                    MonthLabel(week = 0, text = "May", year = 2025),
                    MonthLabel(week = 4, text = "Jun", year = 2025),
                )
        }

        test("january label includes year when crossing into a new year") {
            val labels =
                buildMonthLabels(
                    startDay = LocalDate.of(2024, 12, 2),
                    totalWeeks = 12,
                )

            labels shouldBe
                listOf(
                    MonthLabel(week = 0, text = "Dec", year = 2024),
                    MonthLabel(week = 5, text = "Jan", year = 2025),
                    MonthLabel(week = 9, text = "Feb", year = 2025),
                )
        }

        test("same year labels stay as short month names") {
            val labels =
                buildMonthLabels(
                    startDay = LocalDate.of(2025, 3, 3),
                    totalWeeks = 10,
                )

            labels shouldBe
                listOf(
                    MonthLabel(week = 0, text = "Mar", year = 2025),
                    MonthLabel(week = 5, text = "Apr", year = 2025),
                )
        }
    }
}
