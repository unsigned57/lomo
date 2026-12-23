package com.lomo.domain.usecase

import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.repository.AppVersionRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.SyncInboxRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

class StartupMaintenanceUseCase(
    private val mediaRepository: MediaRepository,
    private val syncAndRebuildUseCase: SyncAndRebuildUseCase,
    private val syncProviderRegistry: SyncProviderRegistry,
    private val appVersionRepository: AppVersionRepository,
    private val syncInboxRepository: SyncInboxRepository,
) {
    suspend fun runDeferredStartupTasks(rootDir: String?, currentVersion: String) {
        coroutineScope {
            launch { warmImageCacheOnStartup() }
            launch { processSyncInboxOnStartup() }
        }
        resyncCachesIfAppVersionChanged(rootDir, currentVersion)
    }

    private suspend fun refreshImages() {
        try {
            mediaRepository.refreshImageLocations()
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Exception) {
            // behavior-contract: silent-result-ok: image-map warmup is optional; missing Direct root is ignored
        }
    }

    private suspend fun warmImageCacheOnStartup() {
        refreshImages()
        try {
            mediaRepository.runOrphanSweepAtOperationBoundary()
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: Exception) {
            // behavior-contract: silent-result-ok: orphan sweep is optional; missing Direct root is a no-op
        }
    }

    private suspend fun processSyncInboxOnStartup() {
        val failure = try {
            syncInboxRepository.ensureDirectoryStructure()
            syncProviderRegistry.get(SyncBackendType.INBOX)?.run {
                sync(UnifiedSyncOperation.PROCESS_PENDING_CHANGES).toSyncFailureOrNull()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error
        }
        // Optional inbox failures must not block startup. Cancellation and conflicts must surface.
        if (failure is SyncConflictException || failure is CancellationException) throw failure
    }

    private suspend fun resyncCachesIfAppVersionChanged(rootDir: String?, currentVersion: String) {
        val lastVersion = appVersionRepository.getLastAppVersionOnce()
        if (lastVersion == currentVersion) return

        if (rootDir != null) {
            syncAndRebuildUseCase()
            refreshImages()
        }
        appVersionRepository.updateLastAppVersion(currentVersion)
    }
}
