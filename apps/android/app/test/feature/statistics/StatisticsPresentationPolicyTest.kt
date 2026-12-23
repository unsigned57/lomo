package com.lomo.app.feature.statistics

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.MemoStatistics
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class StatisticsPresentationPolicyTest : AppFunSpec() {
    init {
        test("given statistics snapshot date when resolving presentation dates then snapshot date drives reports") {
            val stats = sampleStatistics(asOfDate = LocalDate.of(2026, 5, 8))

            val dates = resolveStatisticsSnapshotPresentationDates(stats)

            dates.today shouldBe LocalDate.of(2026, 5, 8)
            dates.weekDays shouldBe 6
        }
    }
}

private fun sampleStatistics(asOfDate: LocalDate): MemoStatistics = MemoStatistics(
    asOfDate = asOfDate,
    totalMemos = 0,
    totalWords = 0,
    totalCharacters = 0,
    averageWordsPerMemo = 0.0,
    totalTags = 0,
    activeDays = 0,
    currentStreak = 0,
    longestStreak = 0,
    memoCountByDate = emptyMap(),
    hourlyDistribution = emptyMap(),
    weeklyHourDistribution = emptyMap(),
    earliestDailyMemoTime = null,
    latestDailyMemoTime = null,
    thisWeekCount = 0,
    lastWeekCount = 0,
    thisMonthCount = 0,
    lastMonthCount = 0,
    thisYearCount = 0,
    lastYearCount = 0,
    tagCounts = emptyList(),
)
