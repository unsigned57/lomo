package com.lomo.domain.usecase

import com.lomo.domain.model.MemoSidebarStatistics
import com.lomo.domain.model.MemoStatistics
import com.lomo.domain.repository.MemoStatisticsRepository
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import java.time.ZoneId

class MemoStatisticsUseCaseTest : DomainFunSpec() {
    init {
        test("invoke passes the sampled zone and as-of date to the repository") {
            runTest {
                val zone = ZoneId.of("Asia/Tokyo")
                val asOfDate = LocalDate.of(2027, 1, 1)
                val expected = MemoStatistics.empty(asOfDate).copy(totalMemos = 4)
                val repository = RecordingMemoStatisticsRepository(result = expected)
                val useCase =
                    MemoStatisticsUseCase(
                        memoStatisticsRepository = repository,
                        dateSnapshotProvider = {
                            MemoStatisticsDateSnapshot(zone = zone, asOfDate = asOfDate)
                        },
                    )

                val stats = useCase()

                stats shouldBe expected
                repository.calls shouldBe listOf(zone to asOfDate)
            }
        }

        test("invoke returns repository statistics without recomputing aggregates") {
            runTest {
                val today = LocalDate.of(2027, 1, 2)
                val expected =
                    MemoStatistics.empty(today).copy(
                        thisYearCount = 9,
                        lastYearCount = 3,
                        currentStreak = 2,
                    )
                val repository = RecordingMemoStatisticsRepository(result = expected)
                val useCase =
                    MemoStatisticsUseCase(
                        memoStatisticsRepository = repository,
                        dateSnapshotProvider = {
                            MemoStatisticsDateSnapshot(zone = ZoneId.of("UTC"), asOfDate = today)
                        },
                    )

                useCase() shouldBe expected
            }
        }

        test("observe samples the date snapshot and emits repository statistics") {
            runTest {
                val zone = ZoneId.of("Asia/Tokyo")
                val asOfDate = LocalDate.of(2027, 1, 3)
                val expected = MemoStatistics.empty(asOfDate).copy(totalMemos = 6)
                val repository = RecordingMemoStatisticsRepository(result = expected)
                val useCase =
                    MemoStatisticsUseCase(
                        memoStatisticsRepository = repository,
                        dateSnapshotProvider = {
                            MemoStatisticsDateSnapshot(zone = zone, asOfDate = asOfDate)
                        },
                    )

                useCase.observe().first() shouldBe expected
                repository.calls shouldBe listOf(zone to asOfDate)
            }
        }
    }

    private class RecordingMemoStatisticsRepository(private val result: MemoStatistics) : MemoStatisticsRepository {
        val calls = mutableListOf<Pair<ZoneId, LocalDate>>()

        override suspend fun getMemoStatistics(zone: ZoneId, today: LocalDate, recentDays: Int?): MemoStatistics {
            calls += zone to today
            return result
        }

        override fun observeMemoStatistics(zone: ZoneId, today: LocalDate): Flow<MemoStatistics> {
            calls += zone to today
            return flowOf(result)
        }

        override fun getSidebarStatisticsFlow(): Flow<MemoSidebarStatistics> =
            flowOf(MemoSidebarStatistics(0, emptyMap(), emptyList()))
    }
}
