package com.lomo.data.sync.pendingreview

import kotlinx.serialization.Serializable

/**
 * One durable Sync Inbox pending-review record scoped to a (workspaceGeneration, backend) key.
 *
 * Property names are the on-disk JSON wire: they must stay stable for existing installs.
 */
@Serializable
data class PendingSyncReviewRecord(
    val workspaceGeneration: String,
    val backend: String,
    val reviewKind: String,
    val timestamp: Long,
    val payloadJson: String,
) {
    init {
        require(workspaceGeneration.isNotBlank()) { "Pending sync review must be scoped to a workspace generation" }
    }
}
