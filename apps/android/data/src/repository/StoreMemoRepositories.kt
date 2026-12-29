package com.lomo.data.repository

import androidx.paging.PagingSource
import com.lomo.data.engine.SessionNativeBridge
import com.lomo.data.engine.engineCommandFailure
import com.lomo.data.engine.store.StoreCommit
import com.lomo.data.engine.store.StoreInvalidationScope
import com.lomo.data.engine.store.StoreMemoCreate
import com.lomo.data.engine.store.StoreMemoFilters
import com.lomo.data.engine.store.StoreMemoQuery
import com.lomo.data.engine.store.StoreMemoSort
import com.lomo.data.engine.store.StoreMemoSortField
import com.lomo.data.engine.store.StorePort
import com.lomo.data.engine.store.StoreReadPort
import com.lomo.data.engine.store.StoreSidebarProjection
import com.lomo.data.engine.store.StoreSortDirection
import com.lomo.data.engine.store.galleryPages
import com.lomo.data.engine.store.memoPages
import com.lomo.data.engine.store.searchPages
import com.lomo.data.engine.store.toDomainMemo
import com.lomo.data.engine.store.toStoreLong
import com.lomo.data.engine.withEngineFailureConversion
import com.lomo.domain.model.DailyReviewCandidatePage
import com.lomo.domain.model.DailyReviewCollectionSource
import com.lomo.domain.model.EditBaseline
import com.lomo.domain.model.EngineCommandFailure
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.EngineDiagnosticEvent
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoContentKind
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoRevisionCursor
import com.lomo.domain.model.MemoRevisionLifecycleState
import com.lomo.domain.model.MemoRevisionPage
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.MemoSidebarStatistics
import com.lomo.domain.model.MemoSortOption
import com.lomo.domain.model.MemoStatistics
import com.lomo.domain.model.MemoTagCount
import com.lomo.domain.model.TagSelection
import com.lomo.domain.model.TagSelectionMode
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoSearchRepository
import com.lomo.domain.repository.MemoStatisticsRepository
import com.lomo.domain.repository.MemoTrashRepository
import com.lomo.domain.repository.MemoVersionRepository
import com.lomo.domain.repository.ReminderCoordinator
import com.lomo.domain.repository.WorkspaceMutationLease
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.SessionCivilDate
import com.lomo.nativebridge.SessionCivilTime
import com.lomo.nativebridge.SessionStatistics
import com.lomo.nativebridge.SessionStatisticsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Reads the active Rust projection without acquiring a write lease.
 * No Room / Kotlin SQLite path remains.
 */
class StoreMemoQueryRepository(
    private val port: StoreReadPort,
    private val invalidation: StoreInvalidationBus,
    private val readiness: EngineReadinessRepository,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    private val previewPrefetcher: (suspend (List<Memo>) -> List<Memo>)? = null,
) : MemoQueryRepository {
    private val pendingMainListFocusIdentity = AtomicReference<String?>(null)
    private val liveMainListSource = AtomicReference<PagingSource<String, Memo>?>(null)

    override fun getGalleryItemsPagingSource(): PagingSource<String, GalleryMemo> =
        port.galleryPages(dispatcherProvider).also { source ->
            invalidation.register(source, GALLERY_INVALIDATION_SCOPES)
        }

    override suspend fun getRecentMemos(limit: Int): List<Memo> = withContext(dispatcherProvider.io) {
        port
            .queryMemos(StoreMemoQuery(), cursor = null, pageSize = limit.coerceAtLeast(1))
            .items
            .map { summary ->
                summary.toDomainMemo(
                    body = summary.bodyPreview,
                    contentKind = MemoContentKind.Preview,
                )
            }
    }

    override fun observeListProjection(): Flow<com.lomo.domain.model.MemoProjectionPublication> =
        invalidation.publicationsFor(MAIN_LIST_INVALIDATION_SCOPES).map { publication ->
            com.lomo.domain.model.MemoProjectionPublication(coreRevision = publication.coreRevision)
        }

    override suspend fun getMemoCount(): Int = withContext(dispatcherProvider.io) {
        if (!readiness.mount.value.admitsProjectionReads) {
            0
        } else {
            val count = port.queryCount(StoreMemoQuery())
            require(count in 0..Int.MAX_VALUE.toLong()) { "memo_count is outside the Kotlin count range" }
            count.toInt()
        }
    }

    override suspend fun getDailyReviewPage(
        options: com.lomo.domain.model.DailyReviewOptions,
        seed: Long,
        cursor: String?,
        limit: Int,
    ): DailyReviewCandidatePage = withContext(dispatcherProvider.io) {
        require(limit in 1..DailyReviewCollectionSource.MAX_PAGE_SIZE) { "Review page size must be between 1 and 200" }
        val sort = options.sort
        val query = com.lomo.domain.model.MemoQuerySpec.fromFilter(filter = options.filter).toStoreQuery().copy(
            sort = StoreMemoSort(
                field = if (sort == com.lomo.domain.model.DailyReviewSort.RANDOM) {
                    StoreMemoSortField.ReviewRandom
                } else {
                    StoreMemoSortField.ReviewMonth
                },
                direction = if (sort == com.lomo.domain.model.DailyReviewSort.RECENT) {
                    StoreSortDirection.Descending
                } else {
                    StoreSortDirection.Ascending
                },
                seed = seed,
                timeZone = ZoneId.systemDefault().normalized().let { zone ->
                    if (zone == java.time.ZoneOffset.UTC) "UTC" else zone.id
                },
            ),
        )
        val page = port.queryMemos(query, cursor?.let { com.lomo.data.engine.store.StorePageCursor(it) }, limit)
        DailyReviewCandidatePage(page.items.map { it.memoId }, page.nextCursor?.encoded)
    }

    override fun getMainListPagingSource(spec: MemoQuerySpec): PagingSource<String, Memo> = port.memoPages(
        query = spec.toStoreQuery(),
        consumeRefreshIdentity = { pendingMainListFocusIdentity.getAndSet(null) },
        dispatcherProvider = dispatcherProvider,
        previewPrefetcher = previewPrefetcher,
    ).also { source ->
        invalidation.register(source, MAIN_LIST_INVALIDATION_SCOPES)
        liveMainListSource.set(source)
    }

    override suspend fun rankInMainListQuery(spec: MemoQuerySpec, id: String): Int? =
        withContext(dispatcherProvider.io) {
            val page =
                port.queryMemos(
                    query = spec.toStoreQuery(),
                    cursor = null,
                    pageSize = 1,
                    startMemoId = id,
                )
            val first = page.items.firstOrNull() ?: return@withContext null
            if (first.memoId != id) {
                return@withContext null
            }
            require(page.itemsBefore in 0..Int.MAX_VALUE.toLong()) {
                "main-list rank ${page.itemsBefore} does not fit a Kotlin index"
            }
            page.itemsBefore.toInt()
        }

    override fun reanchorMainListToIdentity(id: String) {
        pendingMainListFocusIdentity.set(id)
        liveMainListSource.get()?.invalidate()
    }

    override suspend fun getMemoById(id: String): Memo? = withContext(dispatcherProvider.io) {
        port.getMemo(id)?.toDomainMemo()
    }

    override fun isSyncing(): Flow<Boolean> = invalidation.syncing
}

class StoreMemoMutationRepository
internal constructor(
    private val port: StorePort,
    private val reminderScheduler: ReminderCoordinator,
    private val writeLease: WorkspaceMutationLease,
    private val invalidation: StoreInvalidationBus,
    private val diagnostics: EngineDiagnosticsRecorder,
    private val mediaCommit: MemoMediaCommitPipeline,
    private val storagePreferencesRepository: com.lomo.domain.repository.StoragePreferencesRepository,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : MemoMutationRepository,
    WorkspaceStateResolver {
    override suspend fun refreshMemos() {
        withContext(dispatcherProvider.io) {
            invalidation.whileRefreshing {
                val start = TimeSource.Monotonic.markNow()
                try {
                    port.startRebuild(batchSize = 64)
                    recordCommit("memo.refresh", start)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reject("memo.refresh", start, "refresh_failed", failure)
                }
            }
        }
    }

    override suspend fun saveMemo(
        attempt: com.lomo.domain.model.MemoCreateAttempt,
        onAccepted: (memoId: String) -> Unit,
    ): Memo {
        val (saved, notification) = mutate("memo.create") {
            val opId = attempt.operationId.value
            val promotes = mediaCommit.plansForOperation(opId, attempt.draftId)
            val created = port.createMemo(
                StoreMemoCreate(
                    operationId = opId,
                    chronologyEpochMs = attempt.timestampMillis,
                    content = attempt.content,
                    pendingPromotes = promotes,
                    dateFormat = storagePreferencesRepository.getStorageFilenameFormat().first(),
                    timestampFormat = storagePreferencesRepository.getStorageTimestampFormat().first(),
                ),
                onAccepted,
            )
            val memo = checkNotNull(port.getMemo(created.id)?.toDomainMemo()) {
                "Created memo ${created.id} is absent from the projection"
            }
            mediaCommit.publishCommittedMedia(promotes) { memo.imageUrls }
            if (memo.reminders.isNotEmpty()) reminderScheduler.syncForMemo(memo.id)
            memo to created.notification
        }
        notification.getOrThrow()
        return saved
    }

    override suspend fun updateMemo(attempt: com.lomo.domain.model.MemoUpdateAttempt) {
        mutate("memo.update") {
            val baseline = attempt.snapshot.baseline
            val opId = attempt.operationId.value
            val promotes = mediaCommit.plansForOperation(opId, attempt.draftId)
            port.updateMemo(opId, baseline, attempt.content, promotes)
            mediaCommit.publishCommittedMedia(promotes) { port.committedImages(baseline.memoId) }
            reminderScheduler.syncForMemo(baseline.memoId)
        }
    }

    override suspend fun deleteMemo(memo: Memo, operationId: com.lomo.domain.model.MemoOperationId) {
        mutate("memo.delete") {
            val reminderIds = memo.reminders.map { it.reference.opaqueId }.toSet()
            port.deleteMemo(operationId.value, memo.requireSessionCasBaseline())
            reminderScheduler.cancelForMemo(memo.id, reminderIds)
        }
    }

    override suspend fun restoreMemoRevision(
        currentMemo: Memo,
        revision: MemoRevision,
        operationId: com.lomo.domain.model.MemoOperationId,
    ) {
        mutate("memo.history_restore") {
            require(revision.memoId == currentMemo.id) {
                "History revision does not belong to the mutation target"
            }
            val previousReminderIds = currentMemo.reminders.map { it.reference.opaqueId }.toSet()
            port.restoreRevision(operationId.value, currentMemo.requireSessionCasBaseline(), revision.revisionId)
            val restored = port.getMemo(currentMemo.id)?.toDomainMemo()
            if (restored == null) {
                reminderScheduler.cancelForMemo(currentMemo.id, previousReminderIds)
            } else {
                reminderScheduler.syncForMemo(restored.id)
            }
        }
    }

    override suspend fun setMemoPinned(
        memoId: String,
        pinned: Boolean,
        operationId: com.lomo.domain.model.MemoOperationId,
    ) {
        mutate("memo.pin") {
            if (port.getMemo(memoId) != null) port.setPinned(operationId.value, memoId, pinned)
        }
    }

    /** A rejected lease is observable even though the command never entered the store. */
    private suspend fun <T> mutate(label: String, block: suspend () -> T): T {
        val start = TimeSource.Monotonic.markNow()
        var failureCode = "write_admission_refused"
        try {
            return writeLease.withWrite {
                withContext(dispatcherProvider.io) {
                    failureCode = "mutation_failed"
                    block().also { recordCommit(label, start) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reject(label, start, failureCode, failure)
        }
    }

    private fun recordCommit(label: String, start: TimeMark) {
        val publication = invalidation.publications.value
        diagnostics.record(
            EngineDiagnosticEvent.Committed(
                label = label,
                durationMillis = start.elapsedNow().inWholeMilliseconds,
                coreRevision = publication.coreRevision,
                scopes = publication.scopes.map { it.name },
            ),
        )
    }

    private fun reject(label: String, start: TimeMark, code: String, error: Exception): Nothing {
        val failure = (error as? EngineCommandFailureException)?.failure ?: EngineCommandFailure(
            category = EngineFailureCategory.INTERNAL,
            code = code,
            retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
            operationId = null,
            jobId = null,
            diagnostic = error.message ?: error.javaClass.simpleName,
        )
        diagnostics.record(
            EngineDiagnosticEvent.Rejected(
                label = label,
                durationMillis = start.elapsedNow().inWholeMilliseconds,
                failure = failure,
            ),
        )
        throw error
    }
}

internal class StoreMemoSearchRepository(
    private val port: StoreReadPort,
    private val session: SessionNativeBridge,
    private val invalidation: StoreInvalidationBus,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    private val previewCache: com.lomo.data.engine.DataMemoPreviewCache? = null,
) : MemoSearchRepository {
    private val searchEpoch = AtomicLong(0)

    override fun getMemosByTagPagingSource(selection: TagSelection): PagingSource<String, Memo> = browsePages(
        StoreMemoQuery(
            filters = StoreMemoFilters(
                tag = selection.path.value,
                tagSubtree = selection.mode == TagSelectionMode.Subtree,
            ),
        ),
    )

    private fun browsePages(query: StoreMemoQuery): PagingSource<String, Memo> = port.memoPages(
        query = query,
        dispatcherProvider = dispatcherProvider,
        previewPrefetcher = previewCache?.let { cache -> { memos -> cache.prefetchLeadingWindow(memos) } },
    ).also { source ->
        invalidation.register(source, TAG_BROWSE_INVALIDATION_SCOPES)
    }

    override fun searchPagingSource(
        query: String,
        mode: MemoSearchMode,
        filter: MemoListFilter,
    ): PagingSource<String, Memo> {
        val storeQuery = MemoQuerySpec.fromFilter(queryText = query, filter = filter).toStoreQuery()
        if (storeQuery.searchText == null) return browsePages(storeQuery)
        val epoch = searchEpoch.incrementAndGet().toULong()
        val epochStillCurrent = { searchEpoch.get().toULong() == epoch }
        return session.searchPages(
            query = storeQuery,
            mode = mode,
            queryEpoch = epoch,
            dispatcherProvider = dispatcherProvider,
            previewPrefetcher =
            previewCache?.let { cache ->
                { memos -> cache.prefetchLeadingWindow(memos = memos, isStillValid = epochStillCurrent) }
            },
            isEpochCurrent = epochStillCurrent,
        ).also { source ->
            invalidation.register(source, SEARCH_INVALIDATION_SCOPES)
        }
    }

    override suspend fun warmupSearchIndex() {
        kotlinx.coroutines.withContext(dispatcherProvider.io) {
            com.lomo.data.engine.withEngineFailureConversion {
                session.sessionWarmupSearchIndex()
            }
        }
    }
}

internal class StoreMemoStatisticsRepository(
    port: StoreReadPort,
    private val session: SessionNativeBridge,
    private val invalidation: StoreInvalidationBus,
    private val readiness: EngineReadinessRepository,
    applicationScope: CoroutineScope,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : MemoStatisticsRepository {
    private val mountProjectionKey =
        readiness.mount.map { mount ->
            mount.admitsProjectionReads to mount.admittedAuthority?.let { authority ->
                authority.workspaceId to authority.generation
            }
        }.distinctUntilChanged()

    /**
     * A publication is one projection snapshot. Share that bounded read across every sidebar
     * consumer and stop collecting when the application has no observers.
     */
    private val activeSidebarProjection: Flow<StoreSidebarProjection> =
        combine(
            invalidation.publicationsFor(SIDEBAR_INVALIDATION_SCOPES),
            mountProjectionKey,
        ) { _, key ->
            val admitsReads = key.first
            val projection = if (admitsReads) {
                port.sidebarProjection()
            } else {
                StoreSidebarProjection(
                    schemaVersion = 1u,
                    memoCount = 0,
                    dateCounts = emptyList(),
                    tagCounts = emptyList(),
                )
            }
            key to projection
        }.flowOn(dispatcherProvider.io)
            .shareIn(
                scope = applicationScope,
                started = SharingStarted.WhileSubscribed(
                    STATS_PROJECTION_STOP_TIMEOUT_MILLIS,
                    replayExpirationMillis = 0,
                ),
                replay = 1,
            )
            .filter { (key, _) ->
                val current = readiness.mount.value
                key == (
                    current.admitsProjectionReads to current.admittedAuthority?.let { authority ->
                        authority.workspaceId to authority.generation
                    }
                    )
            }
            .map { (_, projection) -> projection }

    override suspend fun getMemoStatistics(zone: ZoneId, today: LocalDate, recentDays: Int?): MemoStatistics =
        withContext(dispatcherProvider.io) {
            loadMemoStatistics(zone, today, readiness.mount.value.admitsProjectionReads, recentDays)
        }

    override fun observeMemoStatistics(zone: ZoneId, today: LocalDate): Flow<MemoStatistics> = combine(
        invalidation.publicationsFor(STATS_INVALIDATION_SCOPES),
        mountProjectionKey,
    ) { _, key ->
        loadMemoStatistics(zone = zone, today = today, admitsReads = key.first)
    }.flowOn(dispatcherProvider.io)

    override fun getSidebarStatisticsFlow(): Flow<MemoSidebarStatistics> = activeSidebarProjection
        .map { projection ->
            MemoSidebarStatistics(
                memoCount = projection.memoCount,
                memoCountByDate =
                projection.dateCounts.associate { bucket ->
                    parseIsoDateFast(bucket.date) to bucket.count
                },
                tagCounts = projection.tagCounts.map { MemoTagCount(it.name, it.count) },
            )
        }.flowOn(dispatcherProvider.io)

    private companion object {
        val SIDEBAR_INVALIDATION_SCOPES =
            setOf(
                StoreInvalidationScope.MemoList,
                StoreInvalidationScope.Trash,
                StoreInvalidationScope.Tags,
                StoreInvalidationScope.Stats,
                StoreInvalidationScope.Full,
            )
        val STATS_INVALIDATION_SCOPES =
            setOf(
                StoreInvalidationScope.MemoList,
                StoreInvalidationScope.Trash,
                StoreInvalidationScope.Stats,
                StoreInvalidationScope.Full,
            )
    }

    private fun loadMemoStatistics(
        zone: ZoneId,
        today: LocalDate,
        admitsReads: Boolean,
        recentDays: Int? = null,
    ): MemoStatistics {
        require(
            recentDays == null || recentDays in 1..MAX_RECENT_STATISTICS_DAYS,
        ) { "Recent days must be between 1 and 366" }
        if (!admitsReads) {
            return MemoStatistics.empty(today)
        }
        return withEngineFailureConversion {
            session
                .sessionStatistics(
                    SessionStatisticsSnapshot(
                        zone = zone.id,
                        asOf = today.toSessionCivilDate(),
                        recentDays = recentDays?.toUInt(),
                    ),
                ).toDomainMemoStatistics()
        }
    }
}

private const val STATS_PROJECTION_STOP_TIMEOUT_MILLIS = 5_000L

class StoreMemoTrashRepository(
    private val port: StorePort,
    private val writeLease: WorkspaceMutationLease,
    private val invalidation: StoreInvalidationBus,
    private val readiness: EngineReadinessRepository,
    private val reminderScheduler: ReminderCoordinator,
    private val mediaRepository: MediaRepository,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
    private val previewPrefetcher: (suspend (List<Memo>) -> List<Memo>)? = null,
) : MemoTrashRepository {
    override fun getDeletedMemosPagingSource(): PagingSource<String, Memo> = port.memoPages(
        query = StoreMemoQuery(filters = StoreMemoFilters(trashOnly = true, includeTrash = true)),
        dispatcherProvider = dispatcherProvider,
        previewPrefetcher = previewPrefetcher,
    ).also { source ->
        invalidation.register(source, TRASH_INVALIDATION_SCOPES)
    }

    override suspend fun restoreMemo(memo: Memo, operationId: com.lomo.domain.model.MemoOperationId) {
        mutate {
            port.restoreMemo(operationId.value, memo.requireSessionCasBaseline())
            reminderScheduler.syncForMemo(memo.id)
        }
    }

    override suspend fun deletePermanently(memo: Memo, operationId: com.lomo.domain.model.MemoOperationId) {
        mutate {
            val reminderIds = memo.reminders.map { it.reference.opaqueId }.toSet()
            port.deletePermanently(operationId.value, memo.requireSessionCasBaseline())
            reminderScheduler.cancelForMemo(memo.id, reminderIds)
            sweepOrphansPostCommit(mediaRepository)
        }
    }

    override suspend fun clearTrash(operationId: com.lomo.domain.model.MemoOperationId) {
        mutate {
            val callerContext = currentCoroutineContext()
            val result =
                port.emptyTrash(
                    operationId = operationId.value,
                    isCancelled = { !callerContext.isActive },
                )
            if (result.deleted.isNotEmpty()) {
                withContext(NonCancellable) {
                    result.deleted.forEach { deleted ->
                        reminderScheduler.cancelForMemo(deleted.memoId, deleted.reminderIds.toSet())
                    }
                    sweepOrphansPostCommit(mediaRepository)
                }
            }
            result.failure?.let { failure ->
                throw EngineCommandFailureException(failure)
            }
            if (result.cancelled) {
                throw CancellationException("Empty trash cancelled")
            }
        }
    }

    /**
     * The orphan sweep is post-commit maintenance: the memo bytes are already durably gone and
     * published, so a sweep failure only defers media reclaim to the next boundary — it must
     * never propagate as the delete's failure. The structured engine failure stays in logcat as
     * the diagnostics channel.
     */
    private suspend fun sweepOrphansPostCommit(mediaRepository: MediaRepository) {
        try {
            mediaRepository.runOrphanSweepAtOperationBoundary()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.w(error, "Post-commit media orphan sweep deferred after failure")
        }
    }

    /** Trash mutations are admitted by the same workspace lease as memo mutations. */
    private suspend fun <T> mutate(block: suspend () -> T): T = writeLease.withWrite {
        withContext(dispatcherProvider.io) {
            readiness.requireProjectionReadable()
            block()
        }
    }
}

private fun EngineReadinessRepository.requireProjectionReadable() {
    if (!mount.value.admitsProjectionReads) {
        throw engineCommandFailure(
            category = EngineFailureCategory.BUSY,
            code = "projection_not_ready",
            retryDisposition = EngineRetryDisposition.TRANSIENT,
            diagnostic = "Trash mutation is waiting for the active workspace projection",
        )
    }
}

/**
 * Version history is durable under `.lomo/history` (Rust).
 * History listing is supplied by the application session; restore uses session restore revision.
 */
internal class StoreMemoVersionRepository(
    private val session: SessionNativeBridge,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : MemoVersionRepository {
    override suspend fun listMemoRevisions(memo: Memo, cursor: MemoRevisionCursor?, limit: Int): MemoRevisionPage =
        withContext(dispatcherProvider.io) {
            val page =
                withEngineFailureConversion {
                    session.sessionListHistory(
                        memo.id,
                        cursor?.encoded,
                        limit.coerceIn(1, 256).toUInt(),
                    )
                }
            val items = page.items.map { item ->
                MemoRevision(
                    revisionId = item.recordId,
                    memoId = memo.id,
                    createdAt = item.createdAtMs,
                    lifecycleState = if (memo.isDeleted) {
                        MemoRevisionLifecycleState.TRASHED
                    } else {
                        MemoRevisionLifecycleState.ACTIVE
                    },
                    memoContent = item.content,
                    isCurrent = item.revision.toStoreLong("revision") == memo.contentRevision,
                )
            }
            MemoRevisionPage(
                items = items,
                nextCursor = page.nextCursor?.let(::MemoRevisionCursor),
            )
        }
}

/** One accepted Rust projection publication. Sequence is unknown only immediately after rebuild. */
data class StoreProjectionPublication(
    val coreRevision: Long,
    val eventSequence: Long?,
    val scopes: Set<StoreInvalidationScope>,
)

/**
 * Monotonic projection-publication boundary replacing Room invalidation guesses after cutover.
 *
 * Rust commit revisions are the only mutation clock. Duplicate/older results are ignored, missing
 * revisions promote to [StoreInvalidationScope.Full], and paging/observer consumers invalidate
 * only when their registered scopes overlap (or unconditionally on [StoreInvalidationScope.Full]).
 * The clock is generational: [reanchor] binds it to the workspace whose store it tracks.
 */
class StoreInvalidationBus(
    private val eventSequenceRequiresFullInvalidate: (lastSeen: Long, incoming: Long) -> Boolean =
        ::transcribedEventSequenceRequiresFullInvalidate,
) {
    private val publicationLock = Any()
    private val _publications =
        MutableStateFlow(
            StoreProjectionPublication(
                coreRevision = 0L,
                eventSequence = 0L,
                scopes = setOf(StoreInvalidationScope.Full),
            ),
        )
    val publications: StateFlow<StoreProjectionPublication> = _publications.asStateFlow()

    /**
     * Emits the current publication immediately upon subscription even when its scopes are
     * disjoint from [scopes] (preventing StateFlow replay drops from stalling [combine]), then
     * forwards only subsequent publications whose scopes overlap [scopes] or promote to empty.
     */
    fun publicationsFor(scopes: Set<StoreInvalidationScope>): Flow<StoreProjectionPublication> {
        val initial = _publications.value
        return _publications
            .filter { publication ->
                publication.scopes.isEmpty() || publication.scopes.any(scopes::contains)
            }
            .onStart { emit(initial) }
            .distinctUntilChanged()
    }
    private val activeScans = MutableStateFlow(0)
    val syncing: Flow<Boolean> = activeScans.map { it > 0 }.distinctUntilChanged()
    private val pagingSources = mutableMapOf<PagingSource<*, *>, Set<StoreInvalidationScope>>()
    private var lastGeneration = 0L
    private var lastCoreRevision = 0L
    private var lastEventSequence: Long? = 0L

    fun register(source: PagingSource<*, *>, scopes: Set<StoreInvalidationScope> = emptySet()) {
        synchronized(publicationLock) {
            pagingSources[source] = scopes
        }
        source.registerInvalidatedCallback {
            synchronized(publicationLock) {
                pagingSources.remove(source)
            }
        }
    }

    /**
     * Binds the publication clock to a newly committed workspace generation. High-water may be
     * lower than the previous workspace; sequence is unknown until the next store commit.
     */
    fun reanchor(generation: Long, highWaterRevision: Long) {
        require(highWaterRevision >= 0L) { "Store reanchor high-water revision must be non-negative" }
        val sources =
            synchronized(publicationLock) {
                require(generation > lastGeneration) {
                    "Invalidation generation must advance (last=$lastGeneration incoming=$generation)"
                }
                lastGeneration = generation
                lastCoreRevision = highWaterRevision
                lastEventSequence = null
                _publications.value =
                    StoreProjectionPublication(
                        coreRevision = highWaterRevision,
                        eventSequence = null,
                        scopes = setOf(StoreInvalidationScope.Full),
                    )
                pagingSources.keys.toList()
            }
        sources.forEach(PagingSource<*, *>::invalidate)
    }

    fun publish(commit: StoreCommit) {
        val sources = synchronized(publicationLock) {
            val decision = acceptPublication(
                coreRevision = commit.coreRevision,
                eventSequence = commit.eventSequence,
                scopes = commit.scopes,
                idempotentReplay = commit.idempotentReplay,
            ) ?: return
            _publications.value = StoreProjectionPublication(lastCoreRevision, lastEventSequence, decision)
            if (StoreInvalidationScope.Full in decision) {
                pagingSources.keys.toList()
            } else {
                pagingSources.entries
                    .filter { (_, scopes) ->
                        scopes.isEmpty() || !java.util.Collections.disjoint(scopes, decision)
                    }
                    .map { (source, _) -> source }
            }
        }
        sources.forEach(PagingSource<*, *>::invalidate)
    }

    fun publishRebuild(highWaterRevision: Long) {
        if (highWaterRevision <= 0L) {
            throw engineCommandFailure(
                category = EngineFailureCategory.INTERNAL,
                code = PROTOCOL_FAILURE_CODE,
                retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                diagnostic = "store rebuild returned a non-positive high-water revision ($highWaterRevision)",
            )
        }
        val sources =
            synchronized(publicationLock) {
                if (highWaterRevision <= lastCoreRevision) {
                    emptyList()
                } else {
                    lastCoreRevision = highWaterRevision
                    lastEventSequence = null
                    _publications.value =
                        StoreProjectionPublication(
                            coreRevision = highWaterRevision,
                            eventSequence = null,
                            scopes = setOf(StoreInvalidationScope.Full),
                        )
                    pagingSources.keys.toList()
                }
            }
        sources.forEach(PagingSource<*, *>::invalidate)
    }

    internal fun whileRefreshing(scan: () -> Unit) {
        activeScans.update { it + 1 }
        try {
            scan()
        } finally {
            activeScans.update { it - 1 }
        }
    }

    private fun acceptPublication(
        coreRevision: Long,
        eventSequence: Long,
        scopes: List<StoreInvalidationScope>,
        idempotentReplay: Boolean,
    ): Set<StoreInvalidationScope>? {
        // A non-positive revision or sequence is not a programming bug in Kotlin: the owner shipped
        // a receipt that violates the publication protocol, so surface it as a structured
        // ProtocolFailure instead of an IllegalArgumentException that callers cannot classify.
        if (coreRevision <= 0L || eventSequence <= 0L) {
            throw engineCommandFailure(
                category = EngineFailureCategory.INTERNAL,
                code = PROTOCOL_FAILURE_CODE,
                retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                diagnostic =
                "store commit receipt violated the publication protocol " +
                    "(coreRevision=$coreRevision, eventSequence=$eventSequence)",
            )
        }
        if (coreRevision < lastCoreRevision) return null
        if (coreRevision == lastCoreRevision) {
            val knownSequence = lastEventSequence
            if (knownSequence == null || eventSequence <= knownSequence) return null
            lastEventSequence = eventSequence
            return setOf(StoreInvalidationScope.Full)
        }
        val previousSequence = lastEventSequence
        val sequenceGap =
            previousSequence != null &&
                eventSequenceRequiresFullInvalidate(previousSequence, eventSequence)
        val revisionContiguous =
            previousSequence != null &&
                lastCoreRevision != Long.MAX_VALUE &&
                coreRevision == lastCoreRevision + 1L
        lastCoreRevision = coreRevision
        lastEventSequence = eventSequence
        return if (!sequenceGap && revisionContiguous && !idempotentReplay && scopes.isNotEmpty()) {
            scopes.toSet()
        } else {
            setOf(StoreInvalidationScope.Full)
        }
    }

    /**
     * Re-anchors the publication clock after the projection itself was replaced (archive import).
     *
     * A replaced projection is a new incarnation: its high-water may be *lower* than the retired
     * one, so comparing revisions would wrongly reject every later commit as stale. Re-anchoring
     * makes the next publication a full re-read instead of a size comparison.
     *
     * The generation clock is minted exclusively by the session's activation counter; a
     * projection replacement must not consume a generation the next activation will still
     * issue, so this re-anchor only resets the revision/sequence watermarks.
     */
    fun reanchorProjection(highWaterRevision: Long) {
        require(highWaterRevision >= 0L) {
            "Re-anchored projection high-water revision must be non-negative"
        }
        val sources =
            synchronized(publicationLock) {
                lastCoreRevision = highWaterRevision
                lastEventSequence = null
                _publications.value =
                    StoreProjectionPublication(
                        coreRevision = highWaterRevision,
                        eventSequence = null,
                        scopes = setOf(StoreInvalidationScope.Full),
                    )
                pagingSources.keys.toList()
            }
        sources.forEach(PagingSource<*, *>::invalidate)
    }

    internal companion object {
        /** Structured code for a receipt that violates the projection publication protocol. */
        const val PROTOCOL_FAILURE_CODE = "store_protocol_failure"
    }
}

private val MAIN_LIST_INVALIDATION_SCOPES = setOf(
    StoreInvalidationScope.MemoList,
    StoreInvalidationScope.Pin,
    StoreInvalidationScope.Full,
)
private val GALLERY_INVALIDATION_SCOPES = setOf(
    StoreInvalidationScope.MemoList,
    StoreInvalidationScope.Pin,
    StoreInvalidationScope.Full,
)
private val TAG_BROWSE_INVALIDATION_SCOPES = setOf(
    StoreInvalidationScope.MemoList,
    StoreInvalidationScope.Tags,
    StoreInvalidationScope.Pin,
    StoreInvalidationScope.Full,
)
private val SEARCH_INVALIDATION_SCOPES = setOf(
    StoreInvalidationScope.Search,
    StoreInvalidationScope.Pin,
    StoreInvalidationScope.Full,
)
private val TRASH_INVALIDATION_SCOPES = setOf(
    StoreInvalidationScope.Trash,
    StoreInvalidationScope.Full,
)

internal fun transcribedEventSequenceRequiresFullInvalidate(lastSeen: Long, incoming: Long): Boolean {
    if (incoming == lastSeen) return false
    if (lastSeen == Long.MAX_VALUE) return true
    return incoming != lastSeen + 1L
}

private fun Memo.requireSessionCasBaseline(): EditBaseline {
    val revision = contentRevision
    val fingerprint = fileFingerprint
    if (revision == null || revision <= 0 || fingerprint.isNullOrBlank()) {
        throw engineCommandFailure(
            category = EngineFailureCategory.CONFLICT,
            code = "edit_baseline_missing",
            retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
            diagnostic = "The memo lacks a committed revision or source fingerprint",
        )
    }
    return EditBaseline(id, revision, fingerprint)
}

/**
 * Maps a domain list query onto a store query. Continuity is a string cursor owned by Rust.
 */
private fun MemoQuerySpec.toStoreQuery(): StoreMemoQuery = StoreMemoQuery(
    searchText = normalizedQueryText.ifBlank { null },
    filters =
    StoreMemoFilters(
        dateFromInclusiveMs = filter.startDate?.toStartOfDayEpochMillis(),
        dateUntilExclusiveMs = filter.endDate?.toExclusiveEndOfDayEpochMillis(),
        hasTodo = filter.hasTodo,
        hasAttachment = filter.hasAttachment,
        hasUrl = filter.hasUrl,
    ),
    sort =
    StoreMemoSort(
        field =
        when (filter.sortOption) {
            MemoSortOption.CREATED_TIME -> StoreMemoSortField.CreatedAt
            MemoSortOption.UPDATED_TIME -> StoreMemoSortField.UpdatedAt
        },
        direction =
        if (filter.sortAscending) {
            StoreSortDirection.Ascending
        } else {
            StoreSortDirection.Descending
        },
    ),
)

private fun LocalDate.toStartOfDayEpochMillis(): Long = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun LocalDate.toExclusiveEndOfDayEpochMillis(): Long? = takeUnless { it == LocalDate.MAX }
    ?.plusDays(1)
    ?.atStartOfDay(ZoneId.systemDefault())
    ?.toInstant()
    ?.toEpochMilli()

private fun LocalDate.toSessionCivilDate(): SessionCivilDate = SessionCivilDate(
    year = year,
    month = monthValue.toUShort(),
    day = dayOfMonth.toUShort(),
)

private fun SessionStatistics.toDomainMemoStatistics(): MemoStatistics {
    val weekly = mutableMapOf<DayOfWeek, MutableMap<Int, Int>>()
    for (row in weeklyHourDistribution) {
        val weekday = DayOfWeek.of(row.weekday.toInt())
        weekly.getOrPut(weekday) { mutableMapOf() }[row.hour.toInt()] =
            row.count.toBoundedInt("weekly_hour_count")
    }
    return MemoStatistics(
        asOfDate = LocalDate.of(asOf.year, asOf.month.toInt(), asOf.day.toInt()),
        totalMemos = totalMemos.toBoundedInt("total_memos"),
        totalWords = totalWords.toBoundedInt("total_words"),
        totalCharacters = totalCharacters.toBoundedInt("total_characters"),
        averageWordsPerMemo = averageWordsPerMemo,
        totalTags = totalTags.toBoundedInt("total_tags"),
        activeDays = activeDays.toBoundedInt("active_days"),
        currentStreak = currentStreak.toBoundedInt("current_streak"),
        longestStreak = longestStreak.toBoundedInt("longest_streak"),
        memoCountByDate =
        memoCountByDate.associate { bucket ->
            LocalDate.of(bucket.year, bucket.month.toInt(), bucket.day.toInt()) to
                bucket.count.toBoundedInt("date_count")
        },
        hourlyDistribution =
        hourlyDistribution.associate { bucket ->
            bucket.hour.toInt() to bucket.count.toBoundedInt("hour_count")
        },
        weeklyHourDistribution = weekly.mapValues { (_, hours) -> hours.toMap() },
        earliestDailyMemoTime = earliestDailyMemoTime?.toLocalTime(),
        latestDailyMemoTime = latestDailyMemoTime?.toLocalTime(),
        thisWeekCount = thisWeekCount.toBoundedInt("this_week_count"),
        lastWeekCount = lastWeekCount.toBoundedInt("last_week_count"),
        thisMonthCount = thisMonthCount.toBoundedInt("this_month_count"),
        lastMonthCount = lastMonthCount.toBoundedInt("last_month_count"),
        thisYearCount = thisYearCount.toBoundedInt("this_year_count"),
        lastYearCount = lastYearCount.toBoundedInt("last_year_count"),
        tagCounts =
        tagCounts.map { tag ->
            MemoTagCount(name = tag.name, count = tag.count.toBoundedInt("tag_count"))
        },
    )
}

private fun SessionCivilTime.toLocalTime(): LocalTime = LocalTime.of(hour.toInt(), minute.toInt(), second.toInt())

private fun ULong.toBoundedInt(field: String): Int {
    require(this <= Int.MAX_VALUE.toULong()) { "$field is outside the Kotlin count range" }
    return toInt()
}

private fun parseIsoDateFast(isoDate: String): LocalDate {
    if (isoDate.length == ISO_DATE_LENGTH && isoDate[ISO_YEAR_END] == '-' && isoDate[ISO_MONTH_END] == '-') {
        val year = parseDigits(isoDate, 0, ISO_YEAR_END)
        val month = parseDigits(isoDate, ISO_YEAR_END + 1, ISO_MONTH_END)
        val day = parseDigits(isoDate, ISO_MONTH_END + 1, ISO_DATE_LENGTH)
        if (year >= 0 && month in 1..MONTHS_PER_YEAR && day in 1..MAX_DAYS_PER_MONTH) {
            return LocalDate.of(year, month, day)
        }
    }
    return LocalDate.parse(isoDate)
}

private fun parseDigits(text: String, start: Int, end: Int): Int {
    var value = 0
    for (index in start until end) {
        val digit = text[index].digitToIntOrNull() ?: return -1
        value = value * DECIMAL_BASE + digit
    }
    return value
}

private const val MAX_RECENT_STATISTICS_DAYS = 366
private const val ISO_DATE_LENGTH = 10
private const val ISO_YEAR_END = 4
private const val ISO_MONTH_END = 7
private const val MONTHS_PER_YEAR = 12
private const val MAX_DAYS_PER_MONTH = 31
private const val DECIMAL_BASE = 10
