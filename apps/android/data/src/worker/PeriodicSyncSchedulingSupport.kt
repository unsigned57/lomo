package com.lomo.data.worker

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.lomo.data.sync.REMOTE_AUTO_SYNC_RETRY_POLICY
import com.lomo.data.sync.SyncScheduledWork
import com.lomo.data.sync.SyncWorkNetworkRequirement

internal const val SYNC_WORK_MAX_RETRY_ATTEMPTS_INPUT_KEY = "sync_work_max_retry_attempts"

internal inline fun <reified T : ListenableWorker> WorkManager.enqueueSyncScheduledWork(
    scheduledWork: SyncScheduledWork,
    inputData: Data,
) {
    val constraints = Constraints.Builder()
    when (scheduledWork.networkRequirement) {
        SyncWorkNetworkRequirement.Connected -> constraints.setRequiredNetworkType(NetworkType.CONNECTED)

        SyncWorkNetworkRequirement.UnmeteredCharging ->
            constraints.setRequiredNetworkType(NetworkType.UNMETERED).setRequiresCharging(true)
    }
    val request = PeriodicWorkRequestBuilder<T>(scheduledWork.interval)
        .setInputData(inputData)
        .setConstraints(constraints.build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, REMOTE_AUTO_SYNC_RETRY_POLICY.backoffDelay)
        .build()
    enqueueUniquePeriodicWork(scheduledWork.uniqueWorkName, ExistingPeriodicWorkPolicy.REPLACE, request)
}
