package com.lomo.app.feature.update

import com.lomo.domain.model.AppUpdateCheckOutcome
import com.lomo.domain.usecase.CheckAppUpdateUseCase

class AppUpdateChecker(private val updates: CheckAppUpdateUseCase) {
    suspend fun checkForStartupUpdate(): AppUpdateCheckOutcome = updates.onStartup().normalizeForDisplay()

    suspend fun checkForManualUpdate(): AppUpdateCheckOutcome = updates().normalizeForDisplay()

    suspend fun getLatestReleaseForDebugPreview(): AppUpdateCheckOutcome = updates.preview().normalizeForDisplay()

    private fun AppUpdateCheckOutcome.normalizeForDisplay(): AppUpdateCheckOutcome = when (this) {
        is AppUpdateCheckOutcome.Available ->
            AppUpdateCheckOutcome.Available(
                update.copy(releaseNotes = normalizeReleaseNotesForDisplay(update.releaseNotes)),
            )

        AppUpdateCheckOutcome.UpToDate,
        is AppUpdateCheckOutcome.Failed,
        -> this
    }

    private fun normalizeReleaseNotesForDisplay(raw: String): String = raw
        .replace(FORCE_UPDATE_MARKER, "")
        .replace("\r\n", "\n")
        .trim()

    private companion object {
        private const val FORCE_UPDATE_MARKER = "[FORCE_UPDATE]"
    }
}
