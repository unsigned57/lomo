package com.lomo.domain.usecase

import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncConflictSet
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.domain.repository.UnifiedSyncProvider
import com.lomo.domain.repository.WorkspaceStateResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

class SyncAndRebuildUseCase(
    private val memoRepository: WorkspaceStateResolver,
    private val syncProviderRegistry: SyncProviderRegistry,
    private val syncPolicyRepository: SyncPolicyRepository,
) {
    suspend operator fun invoke(forceSync: Boolean = false) {
        syncProviderRegistry
            .get(SyncBackendType.INBOX)
            ?.sync(UnifiedSyncOperation.PROCESS_PENDING_CHANGES)
            ?.toSyncFailureOrNull()
            ?.let { throw it }

        val active = syncProviderRegistry.active(syncPolicyRepository.observeRemoteSyncBackend().first())
        val failure = when {
            active == null -> null

            forceSync -> active.failureOrNull(UnifiedSyncOperation.MANUAL_SYNC)

            active.isSyncOnRefreshEnabled().first() && active.isEnabled().first() ->
                active.failureOrNull(UnifiedSyncOperation.REFRESH_SYNC)

            else -> null
        }
        memoRepository.refreshMemos()
        if (forceSync && failure != null) throw failure
    }

    private suspend fun UnifiedSyncProvider.failureOrNull(operation: UnifiedSyncOperation): Exception? = try {
        sync(operation).toSyncFailureOrNull()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        error
    }
}

class SyncConflictException(val conflicts: SyncConflictSet) :
    Exception("Sync conflict detected: ${conflicts.files.size} file(s)")
