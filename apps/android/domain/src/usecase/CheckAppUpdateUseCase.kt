package com.lomo.domain.usecase

import com.lomo.domain.model.AppUpdateCheckOutcome
import com.lomo.domain.model.AppUpdateFetchException
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.LatestAppRelease
import com.lomo.domain.repository.AppRuntimeInfoRepository
import com.lomo.domain.repository.AppUpdateRepository
import com.lomo.domain.repository.SecurityPreferencesRepository
import kotlinx.coroutines.flow.first

class CheckAppUpdateUseCase(
    private val appUpdateRepository: AppUpdateRepository,
    private val appRuntimeInfoRepository: AppRuntimeInfoRepository,
    private val preferencesRepository: SecurityPreferencesRepository,
) {
    suspend fun onStartup(): AppUpdateCheckOutcome =
        if (preferencesRepository.isCheckUpdatesOnStartupEnabled().first()) invoke() else AppUpdateCheckOutcome.UpToDate

    suspend operator fun invoke(): AppUpdateCheckOutcome = load { release ->
        evaluateAppUpdate(
            release = release,
            currentVersionName = appRuntimeInfoRepository.getCurrentVersionName(),
            currentVersionCode = appRuntimeInfoRepository.getCurrentVersionCode(),
        )
    }

    suspend fun preview(): AppUpdateCheckOutcome = load { it.toAppUpdateInfo() }

    private suspend fun load(select: suspend (LatestAppRelease) -> AppUpdateInfo?): AppUpdateCheckOutcome {
        val latest = try {
            appUpdateRepository.fetchLatestRelease()
        } catch (error: AppUpdateFetchException) {
            return AppUpdateCheckOutcome.Failed(error.failure)
        }
        val selected = select(latest) ?: return AppUpdateCheckOutcome.UpToDate
        return AppUpdateCheckOutcome.Available(selected)
    }
}
