package com.lomo.data.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.time.Duration

/**
 * Schedules local projection refresh and idle integrity maintenance.
 *
 * The refresh fact is local (projection rebuild); remote-sync scheduling is owned by
 * [RustSyncScheduler]. Repositories and settings never enqueue work directly — every
 * WorkManager mutation exits through this scheduler package (audit B03/B05).
 */
class CoreSyncScheduler(private val context: Context) {
    fun ensureActive() {
        val syncRequest =
            PeriodicWorkRequestBuilder<SyncWorker>(Duration.ofHours(1))
                .setConstraints(
                    Constraints
                        .Builder()
                        .setRequiresCharging(true)
                        .setRequiresDeviceIdle(true)
                        .build(),
                ).build()

        val integrityRequest = PeriodicWorkRequestBuilder<ProjectionMaintenanceWorker>(Duration.ofDays(1))
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiresDeviceIdle(true)
                    .build(),
            ).build()
        val workManager = WorkManager.getInstance(context)
        workManager.enqueueUniquePeriodicWork(SyncWorker.WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, syncRequest)
        workManager.enqueueUniquePeriodicWork(
            ProjectionMaintenanceWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            integrityRequest,
        )
    }
}
