package com.lomo.domain.repository

/** Re-read the active workspace and publish the updated memo projection. */
fun interface WorkspaceStateResolver {
    suspend fun refreshMemos()
}
