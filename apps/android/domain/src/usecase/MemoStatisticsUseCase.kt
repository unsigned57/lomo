package com.lomo.domain.usecase

import com.lomo.domain.model.MemoSidebarStatistics
import com.lomo.domain.model.MemoStatistics
import com.lomo.domain.repository.MemoStatisticsRepository
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.time.ZoneId

data class MemoStatisticsDateSnapshot(val zone: ZoneId, val asOfDate: LocalDate)

class MemoStatisticsUseCase(
    private val memoStatisticsRepository: MemoStatisticsRepository,
    private val dateSnapshotProvider: () -> MemoStatisticsDateSnapshot = {
        val zone = ZoneId.systemDefault()
        MemoStatisticsDateSnapshot(
            zone = zone,
            asOfDate = LocalDate.now(zone),
        )
    },
) {
    suspend operator fun invoke(recentDays: Int? = null): MemoStatistics {
        val dateSnapshot = dateSnapshotProvider()
        return memoStatisticsRepository.getMemoStatistics(
            zone = dateSnapshot.zone,
            today = dateSnapshot.asOfDate,
            recentDays = recentDays,
        )
    }

    fun sidebar(): Flow<MemoSidebarStatistics> = memoStatisticsRepository.getSidebarStatisticsFlow()

    fun observe(): Flow<MemoStatistics> {
        val dateSnapshot = dateSnapshotProvider()
        return memoStatisticsRepository.observeMemoStatistics(
            zone = dateSnapshot.zone,
            today = dateSnapshot.asOfDate,
        )
    }
}
