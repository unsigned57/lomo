package com.lomo.data.repository

import com.lomo.data.engine.media.PendingMediaStageRegistry
import com.lomo.data.engine.sha256Hex
import com.lomo.data.engine.store.StoreMemoCreate
import com.lomo.data.engine.store.StoreMemoCreator
import com.lomo.data.engine.store.StoreReadPort
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncReviewItem
import com.lomo.domain.model.SyncReviewItemState
import com.lomo.domain.model.SyncReviewResolution
import com.lomo.domain.model.SyncReviewResolutionChoice
import com.lomo.domain.model.SyncReviewSession
import com.lomo.domain.model.UnifiedSyncError
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncPhase
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.model.UnifiedSyncState
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.StoragePreferencesRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.domain.repository.WorkspaceMutationLease
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class SyncInboxRepositoryImpl(
    private val directories: DirectorySettingsRepository,
    private val preferences: SyncInboxPreferencesRepository,
    private val reviews: PendingInboxReviews,
    private val files: InboxFiles,
    private val importer: InboxImporter,
    private val writeLease: WorkspaceMutationLease,
    private val dispatchers: DispatcherProvider,
) : SyncInboxRepository {
    private val backend = SyncBackendType.INBOX
    private val state = MutableStateFlow<UnifiedSyncState>(UnifiedSyncState.Idle)
    private val operations = Mutex()

    override fun syncState(): Flow<UnifiedSyncState> = state

    override suspend fun ensureDirectoryStructure() {
        val location = directories.currentLocation(StorageArea.SYNC_INBOX) ?: return
        withContext(dispatchers.io) { files.open(location.raw, create = true) }
    }

    override suspend fun sync(operation: UnifiedSyncOperation): UnifiedSyncResult {
        if (!preferences.isSyncInboxEnabled().first()) {
            state.value = UnifiedSyncState.Idle
            return UnifiedSyncResult.Success(backend, "Sync inbox is disabled")
        }
        return withInbox(UnifiedSyncPhase.LISTING) { directory, drops ->
            val previous = reviews.resume(directory.id, drops)
            val review = previous ?: reviews.save(directory.id, drops, System.currentTimeMillis())
            when {
                review == null -> success("No sync inbox changes")
                previous == null -> display(review, "Sync inbox review required")
                else -> display(review, "Pending sync inbox review")
            }
        }
    }

    override suspend fun resolveReview(
        resolution: SyncReviewResolution,
        review: SyncReviewSession,
    ): UnifiedSyncResult = withInbox(UnifiedSyncPhase.INITIALIZING) { directory, drops ->
        val active = reviews.resume(directory.id, drops)
        if (active != review) {
            return@withInbox failure("Sync inbox review has changed. Refresh it before applying any choices.")
        }
        val paths = active.items.mapTo(mutableSetOf(), SyncReviewItem::relativePath)
        val remaining = importer.apply(directory, drops, paths, resolution)
        val pending = reviews.save(directory.id, remaining, active.timestamp)
        if (pending == null) success("Sync inbox review resolved") else display(pending, "Pending sync inbox review")
    }

    /** A workspace transition must wait for the whole batch. Two decisions cannot consume the same review. */
    private suspend fun withInbox(
        phase: UnifiedSyncPhase,
        block: suspend (InboxDirectory, List<InboxDrop>) -> UnifiedSyncResult,
    ): UnifiedSyncResult = withContext(dispatchers.io) {
        operations.withLock {
            writeLease.withWriteOrNull {
                val running = UnifiedSyncState.Running(backend, phase)
                state.value = running
                try {
                    val location = directories.currentLocation(StorageArea.SYNC_INBOX)
                        ?: return@withWriteOrNull notConfigured()
                    val directory = files.open(location.raw, create = phase == UnifiedSyncPhase.LISTING)
                    block(directory, files.inspect(directory))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failure(error.message ?: "Sync inbox failed", error)
                } finally {
                    state.compareAndSet(running, UnifiedSyncState.Idle)
                }
            } ?: failure("Workspace writes are unavailable")
        }
    }

    private fun display(review: SyncReviewSession, message: String): UnifiedSyncResult.Review {
        state.value = UnifiedSyncState.ReviewRequired(backend, review)
        return UnifiedSyncResult.Review(backend, message, review)
    }

    private fun success(message: String): UnifiedSyncResult.Success {
        state.value = UnifiedSyncState.Success(backend, System.currentTimeMillis(), message)
        return UnifiedSyncResult.Success(backend, message)
    }

    private fun failure(message: String, cause: Throwable? = null): UnifiedSyncResult.Error {
        val error = UnifiedSyncError(provider = backend, message = message, cause = cause)
        state.value = UnifiedSyncState.Error(error, System.currentTimeMillis())
        return UnifiedSyncResult.Error(backend, error)
    }

    private fun notConfigured(): UnifiedSyncResult.NotConfigured {
        state.value = UnifiedSyncState.NotConfigured(backend)
        return UnifiedSyncResult.NotConfigured(
            backend,
            UnifiedSyncError(provider = backend, message = "Sync inbox is not configured"),
        )
    }
}

internal class InboxImporter(
    private val storage: StoragePreferencesRepository,
    private val writer: StoreMemoCreator,
    private val reader: StoreReadPort,
    private val stages: PendingMediaStageRegistry,
    private val media: CommittedMediaLocationSink,
) {
    suspend fun apply(
        directory: InboxDirectory,
        drops: List<InboxDrop>,
        reviewed: Set<String>,
        resolution: SyncReviewResolution,
    ): List<InboxDrop> {
        val imported = mutableMapOf<String, String>()
        val remaining = drops.filterNot { drop ->
            val name = drop.item.relativePath
            val choice = resolution.perItemChoices[name]
            if (name !in reviewed || drop.item.state != SyncReviewItemState.READY_TO_IMPORT || choice == null) {
                return@filterNot false
            }
            if (choice == SyncReviewResolutionChoice.SKIP_FOR_NOW) return@filterNot false
            if (choice == SyncReviewResolutionChoice.KEEP_LOCAL) {
                stages.releaseIncoming(name)
            } else {
                val target = if (choice == SyncReviewResolutionChoice.KEEP_INCOMING) {
                    drop.item.incomingContent
                } else {
                    drop.item.suggestion?.mergedText
                }
                if (target == null || !commit(drop, target)) return@filterNot false
                imported.putAll(drop.attachments)
            }
            directory.deleteIfUnchanged(drop.path, checkNotNull(drop.originalDigest))
        }
        // An unreadable drop may share any source. Unreviewed or skipped drops retain their own media.
        if (remaining.none { it.originalDigest == null }) {
            remaining.forEach { imported.keys.removeAll(it.attachments.keys) }
            imported.forEach { (path, digest) -> directory.deleteIfUnchanged(path, digest) }
        }
        return remaining.filter { it.item.relativePath in reviewed }
    }

    private suspend fun commit(drop: InboxDrop, target: String): Boolean {
        val operationId = "inbox-import-" + "${drop.path}\u0000$target".sha256Hex()
        val promotes = stages.plansForIncomingOperation(operationId, drop.item.relativePath)
        val request = StoreMemoCreate(
            operationId = operationId,
            content = target,
            pendingPromotes = promotes,
            chronologyEpochMs = drop.item.incomingLastModified?.takeIf { it > 0 },
            dateFormat = storage.getStorageFilenameFormat().first(),
            timestampFormat = storage.getStorageTimestampFormat().first(),
        )
        val created = try {
            writer.createMemo(request).also { it.notification.getOrThrow() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // behavior-contract: silent-result-ok: keep the source pending to retry the same operation.
            Timber.w(error, "Sync inbox commit pending for %s", drop.path)
            return false
        }
        media.publishCommittedMedia(promotes) { reader.committedImages(created.id) }
        return true
    }
}
