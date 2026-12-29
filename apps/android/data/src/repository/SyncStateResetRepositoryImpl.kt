package com.lomo.data.repository

import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.sync.pendingreview.FileBackedPendingReviewTable
import com.lomo.domain.repository.SyncStateResetRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.withContext

class SyncStateResetRepositoryImpl(
    private val pendingReviewTable: FileBackedPendingReviewTable,
    private val workspaceRoot: WorkspaceFilesystemRoot,
    private val remoteSync: RemoteSyncRepository,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : SyncStateResetRepository {
    override suspend fun resetWorkspaceScopedSyncState() = withContext(dispatcherProvider.io) {
        val root = workspaceRoot.absolutePathOrNull()
        if (!root.isNullOrBlank()) {
            remoteSync.resetControlTree(root)
        }
        pendingReviewTable.clearAll()
    }
}
