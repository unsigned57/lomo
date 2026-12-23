package com.lomo.app.feature.common

import kotlinx.coroutines.flow.SharingStarted

internal const val APP_FLOW_STOP_TIMEOUT_MILLIS = 5_000L

internal fun appWhileSubscribed(): SharingStarted = SharingStarted.WhileSubscribed(APP_FLOW_STOP_TIMEOUT_MILLIS)

/** A stopped sidebar must not replay counts or tags from a workspace that is no longer open. */
internal val statisticsSharing = SharingStarted.WhileSubscribed(
    APP_FLOW_STOP_TIMEOUT_MILLIS,
    replayExpirationMillis = 0,
)
