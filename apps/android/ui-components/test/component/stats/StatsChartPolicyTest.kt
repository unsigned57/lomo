package com.lomo.ui.component.stats

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class StatsChartPolicyTest : UiComponentsFunSpec() {
    init {
        test("given many tag slices when resolving bars then top ten are ordered with fractions") {
            val slices =
                (1..12)
                    .map { index -> ChartTagSlice(name = "tag-$index", count = index) }
                    .shuffled()

            val bars = resolveTagDistributionBars(slices)

            bars.map { it.slice.name } shouldContainExactly
                listOf("tag-12", "tag-11", "tag-10", "tag-9", "tag-8", "tag-7", "tag-6", "tag-5", "tag-4", "tag-3")
            bars.first().fraction shouldBe 1f
            bars.last().fraction shouldBe 0.25f
        }

        test("given explicit today when resolving heatmap window then future dates are excluded") {
            val today = LocalDate.of(2026, 5, 22)
            val futureDate = today.plusDays(1)
            val futureMaximumDate = today.plusMonths(3)
            val memoCountByDate =
                mapOf(
                    today.minusDays(370) to 2,
                    today.minusDays(1) to 3,
                    today to 4,
                    futureDate to 9,
                    futureMaximumDate to 10,
                )

            val window =
                resolveCalendarHeatmapWindow(
                    today = today,
                    memoCountByDate = memoCountByDate,
                )

            window.today shouldBe today
            val cells = window.years.flatMap { buildHeatmapCells(it.startDay, today, it.weeks, memoCountByDate) }
            cells.any { it.date.isAfter(today) } shouldBe false
            cells.first().date.isAfter(today) shouldBe false
            cells.last().date shouldBe today
            cells.associate { it.date to it.count }[today] shouldBe 4
        }

        test("given fifty years of activity when laid out then each date belongs to a single bounded year canvas") {
            val today = LocalDate.of(2026, 1, 1)
            val firstActivity = today.minusYears(50)
            val counts = mapOf(firstActivity to 1, today to 2)
            val window = resolveCalendarHeatmapWindow(today, counts)
            val days = window.years.flatMap { year ->
                buildHeatmapCells(year.startDay, today, year.weeks, counts)
            }
            window.years.all { it.weeks in 1..53 } shouldBe true
            days.zipWithNext().all { (first, next) -> first.date.plusDays(1) == next.date } shouldBe true
            days.first { it.date == firstActivity }.count shouldBe 1
            days.last().date shouldBe today
        }
    }
}
