package com.lomo.app.feature.update

import com.lomo.app.util.runSuspendCatching
import com.lomo.domain.model.AppUpdateCheckOutcome
import com.lomo.domain.model.AppUpdateInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class UpdateStartupOrchestrator
internal constructor(
    private val startupUpdateCheck: suspend () -> AppUpdateCheckOutcome,
) {
    constructor(appUpdateChecker: AppUpdateChecker) : this(
        startupUpdateCheck = appUpdateChecker::checkForStartupUpdate,
    )

    private val _dialogState = MutableStateFlow<AppUpdateInfo?>(null)
    val dialogState: StateFlow<AppUpdateInfo?> = _dialogState.asStateFlow()

    private var startupCheckConsumed = false
    private var activeStartupCheckJob: Job? = null

    fun triggerStartupCheck(scope: CoroutineScope) {
        if (startupCheckConsumed || activeStartupCheckJob?.isActive == true) {
            return
        }
        val startupCheckJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val updateResult = runSuspendCatching { startupUpdateCheck() }
                    if (updateResult.isSuccess) {
                        val outcome = updateResult.getOrThrow()
                        // A check that ran to completion consumes the once-per-startup slot;
                        // a Failed check did not complete, so a later trigger may retry.
                        if (outcome !is AppUpdateCheckOutcome.Failed) {
                            startupCheckConsumed = true
                        }
                        // Startup checks stay silent: only an Available outcome presents a
                        // dialog; UpToDate/Failed never surface UI.
                        (outcome as? AppUpdateCheckOutcome.Available)
                            ?.let { available ->
                                _dialogState.value = available.update
                            }
                    }
                } finally {
                    if (activeStartupCheckJob === coroutineContext[Job]) {
                        activeStartupCheckJob = null
                    }
                }
            }
        activeStartupCheckJob = startupCheckJob
        startupCheckJob.start()
    }

    fun dismissUpdateDialog() {
        _dialogState.value = null
    }

    fun consumeUpdateDialog(): AppUpdateInfo? {
        val update = _dialogState.value
        _dialogState.value = null
        return update
    }
}
