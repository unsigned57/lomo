package com.lomo.data.engine

import com.lomo.nativebridge.SyncBackendConfigDto
import com.lomo.nativebridge.SyncConflictPageDto
import com.lomo.nativebridge.SyncConflictResolutionDto
import com.lomo.nativebridge.SyncCyclePlanSummaryDto

internal interface WorkspaceMediaSyncBridge {
    fun runMediaSync(
        workspaceRoot: String,
        config: SyncBackendConfigDto,
        leaseId: String,
        coldAudit: Boolean,
    ): SyncCyclePlanSummaryDto

    fun runColdSyncAudit(workspaceRoot: String, config: SyncBackendConfigDto, leaseId: String): SyncCyclePlanSummaryDto

    fun mediaSyncConflicts(workspaceRoot: String, config: SyncBackendConfigDto, cursor: UInt): SyncConflictPageDto

    fun resolveMediaSyncConflict(
        workspaceRoot: String,
        config: SyncBackendConfigDto,
        revision: ULong,
        resolution: SyncConflictResolutionDto,
    )
}
