package com.lomo.data.testing

import com.lomo.data.engine.sync.RemoteSyncCyclePlanSummary
import com.lomo.data.engine.sync.RemoteSyncCycleStatus

internal fun idleCycleStatus(): RemoteSyncCycleStatus = RemoteSyncCycleStatus(
    hasRecord = false,
    cycleSeq = 0L,
    cycleId = "",
    fenceKey = "",
    backendKind = "",
    sessionId = "",
    applyRemote = false,
    phase = "idle",
    stage = "finished",
    ensurePresentCount = 0,
    ensureAbsentCount = 0,
    pullPresentCount = 0,
    openConflictCount = 0,
    holdCount = 0,
    localEntryCount = 0,
    remoteListedCount = 0,
    baselineEntryCount = 0,
    pagesApplied = 0,
    baselineAdvanced = false,
    retryDisposition = "never",
    failureCode = null,
    failureMessage = null,
    cancelRequested = false,
    startedAtMs = 0L,
    updatedAtMs = 0L,
    finishedAtMs = null,
    lastSuccessfulAtMs = null,
    stateStamp = 0L,
)

internal fun cyclePlanSummary(): RemoteSyncCyclePlanSummary = RemoteSyncCyclePlanSummary(
    sessionId = "session-cycle",
    sessionKind = "incremental",
    sessionRevision = 1L,
    baselineEstablished = false,
    ensurePresentCount = 0,
    ensureAbsentCount = 0,
    pullPresentCount = 0,
    openConflictCount = 0,
    holdCount = 0,
    openConflictPaths = 0,
    conflictRevision = null,
    retryDisposition = "after_user_action",
)
