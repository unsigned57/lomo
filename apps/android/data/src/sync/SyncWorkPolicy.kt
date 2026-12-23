package com.lomo.data.sync

import com.lomo.data.worker.RustSyncWorker
import java.time.Duration

data class SyncScheduledWork(
    val uniqueWorkName: String,
    val interval: Duration,
    val networkRequirement: SyncWorkNetworkRequirement,
)

data class SyncWorkRetryPolicy(val maxAttempts: Int, val backoffDelay: Duration) {
    init {
        require(maxAttempts > 0) { "Sync work retry maxAttempts must be positive" }
        require(!backoffDelay.isNegative && !backoffDelay.isZero) { "Sync work backoffDelay must be positive" }
    }
}

enum class SyncWorkNetworkRequirement {
    Connected,
    UnmeteredCharging,
}

class RustSyncWorkPolicyPlanner {
    fun planAutoSchedule(interval: String): SyncScheduledWork = SyncScheduledWork(
        uniqueWorkName = RustSyncWorker.WORK_NAME,
        interval = REMOTE_AUTO_SYNC_INTERVALS[interval] ?: DEFAULT_REMOTE_AUTO_SYNC_INTERVAL,
        networkRequirement = SyncWorkNetworkRequirement.Connected,
    )

    fun planColdAudit(): SyncScheduledWork = SyncScheduledWork(
        uniqueWorkName = RustSyncWorker.COLD_AUDIT_WORK_NAME,
        interval = Duration.ofHours(COLD_AUDIT_INTERVAL_HOURS),
        networkRequirement = SyncWorkNetworkRequirement.UnmeteredCharging,
    )
}

private val DEFAULT_REMOTE_AUTO_SYNC_INTERVAL: Duration = Duration.ofHours(REMOTE_AUTO_SYNC_HOURS_1)

internal val REMOTE_AUTO_SYNC_RETRY_POLICY =
    SyncWorkRetryPolicy(
        maxAttempts = 3,
        backoffDelay = Duration.ofMinutes(15),
    )

private const val COLD_AUDIT_INTERVAL_HOURS = 12L
private const val REMOTE_AUTO_SYNC_MINUTES_30 = 30L
private const val REMOTE_AUTO_SYNC_HOURS_1 = 1L
private const val REMOTE_AUTO_SYNC_HOURS_6 = 6L
private const val REMOTE_AUTO_SYNC_HOURS_12 = 12L
private const val REMOTE_AUTO_SYNC_HOURS_24 = 24L

private val REMOTE_AUTO_SYNC_INTERVALS =
    mapOf(
        "30min" to Duration.ofMinutes(REMOTE_AUTO_SYNC_MINUTES_30),
        "1h" to Duration.ofHours(REMOTE_AUTO_SYNC_HOURS_1),
        "6h" to Duration.ofHours(REMOTE_AUTO_SYNC_HOURS_6),
        "12h" to Duration.ofHours(REMOTE_AUTO_SYNC_HOURS_12),
        "24h" to Duration.ofHours(REMOTE_AUTO_SYNC_HOURS_24),
    )
