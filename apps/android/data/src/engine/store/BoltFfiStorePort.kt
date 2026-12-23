package com.lomo.data.engine.store

import com.lomo.data.engine.media.MediaPromotePlan
import com.lomo.data.engine.toEngineCommandFailure
import com.lomo.data.engine.withEngineFailureConversion
import com.lomo.data.reminder.toNativeSnoozeInterval
import com.lomo.data.repository.StoreInvalidationBus
import com.lomo.domain.model.EditBaseline
import com.lomo.domain.model.ReminderInterval
import com.lomo.nativebridge.ReminderTokenMutationKind
import com.lomo.nativebridge.SessionCreateMemoRequest
import com.lomo.nativebridge.SessionMemoRequest
import com.lomo.nativebridge.SessionMemoVersion
import com.lomo.nativebridge.SessionPinMemoRequest
import com.lomo.nativebridge.SessionReminderAction
import com.lomo.nativebridge.SessionRestoreRevisionRequest
import com.lomo.nativebridge.SessionUpdateMemoRequest
import com.lomo.nativebridge.MediaPromotePlanDto as BridgePromotePlan
import com.lomo.nativebridge.MediaStagedDto as BridgeStaged
import com.lomo.nativebridge.StoreMemoCommit as NativeCommit
import com.lomo.nativebridge.StoreMemoQuery as BridgeMemoQuery
import com.lomo.nativebridge.StoreMemoQueryBoundary as BridgeMemoQueryBoundary
import com.lomo.nativebridge.StoreMemoSort as BridgeMemoSort
import com.lomo.nativebridge.StoreMemoSortField as BridgeMemoSortField
import com.lomo.nativebridge.StorePageCursor as BridgePageCursor
import com.lomo.nativebridge.StoreSortDirection as BridgeSortDirection

/** Maps store queries and publishes every accepted Rust receipt at the native boundary. */
internal class BoltFfiStorePort(
    private val bridge: StoreNativeBridge,
    private val session: com.lomo.data.engine.SessionNativeBridge,
    private val invalidation: StoreInvalidationBus,
) : StorePort {
    override fun queryMemos(
        query: StoreMemoQuery,
        cursor: StorePageCursor?,
        pageSize: Int,
        startMemoId: String?,
        backward: Boolean,
    ): StoreMemoPage {
        val page = withEngineFailureConversion {
            bridge.queryMemos(
                query.toNativeQuery(),
                cursor?.let { BridgePageCursor(encoded = it.encoded) },
                pageSize.toUInt(),
                startMemoId,
                backward,
            )
        }
        return StoreMemoPage(
            items = page.items.map { it.toStoreSummary() },
            nextCursor = page.nextCursor?.let { StorePageCursor(encoded = it.encoded) },
            highWaterRevision = page.highWaterRevision.toStoreLong("high_water_revision"),
            queryFingerprint = page.queryFingerprint,
            prevCursor = page.prevCursor?.let { StorePageCursor(encoded = it.encoded) },
            itemsBefore = page.itemsBefore.toStoreLong("items_before"),
            itemsAfter = page.itemsAfter.toStoreLong("items_after"),
        )
    }

    override fun queryGalleryPage(
        cursor: StorePageCursor?,
        pageSize: Int,
        startMemoId: String?,
        backward: Boolean,
    ): StoreGalleryPage {
        val page = withEngineFailureConversion {
            bridge.queryGalleryPage(
                cursor?.let { BridgePageCursor(encoded = it.encoded) },
                pageSize.toUInt(),
                startMemoId,
                backward,
            )
        }
        return StoreGalleryPage(
            items =
            page.items.map { item ->
                StoreGalleryItem(
                    memoId = item.memoId,
                    sourcePath = item.sourcePath,
                    timePart = item.timePart,
                    createdAtMs = item.createdAtMs,
                    updatedAtMs = item.updatedAtMs,
                    isPinned = item.isPinned,
                    contentRevision = item.contentRevision.toStoreLong("content_revision"),
                    fileFingerprint = item.fileFingerprint,
                    imageUrls = item.imageUrls,
                    layoutBandId = item.layoutBandId,
                    primaryImageGeometry = item.primaryImageGeometry?.let { geometry ->
                        com.lomo.domain.model.GalleryImageGeometry(
                            sourceKey = geometry.sourceKey,
                            width = geometry.width.toInt(),
                            height = geometry.height.toInt(),
                            placeholderArgb = geometry.placeholderArgb?.toInt(),
                            thumbHash = geometry.thumbhash,
                        )
                    },
                )
            },
            nextCursor = page.nextCursor?.let { StorePageCursor(encoded = it.encoded) },
            prevCursor = page.prevCursor?.let { StorePageCursor(encoded = it.encoded) },
            highWaterRevision = page.highWaterRevision.toStoreLong("high_water_revision"),
            queryFingerprint = page.queryFingerprint,
        )
    }

    override fun getMemo(memoId: String): StoreMemoSnapshot? {
        val snap = withEngineFailureConversion { bridge.getMemo(memoId) } ?: return null
        return StoreMemoSnapshot(summary = snap.summary.toStoreSummary(), body = snap.body)
    }

    override fun queryCount(query: StoreMemoQuery): Long = withEngineFailureConversion {
        bridge.queryCount(query.toNativeQuery()).toStoreLong("query_count")
    }

    override fun sidebarProjection(): StoreSidebarProjection {
        val projection = withEngineFailureConversion { bridge.sidebarProjection() }
        require(projection.schemaVersion == 1u) { "Unsupported sidebar projection schema ${projection.schemaVersion}" }
        return StoreSidebarProjection(
            schemaVersion = projection.schemaVersion,
            memoCount = projection.memoCount.toSidebarCount("memo_count"),
            dateCounts =
            projection.dateCounts.map {
                StoreSidebarDateCount(it.date, it.count.toSidebarCount("date_count"))
            },
            tagCounts =
            projection.tagCounts.map {
                StoreSidebarTagCount(it.name, it.count.toSidebarCount("tag_count"))
            },
        )
    }

    override fun queryReminderPlan(nowUtcMs: Long): StoreReminderPlan {
        val plan =
            withEngineFailureConversion { session.sessionReminderPlan(nowUtcMs) }
        return StoreReminderPlan(
            alarms =
            plan.alarms.map { alarm ->
                StorePlannedAlarm(
                    occurrenceId = alarm.occurrenceId,
                    opaqueId = alarm.opaqueId,
                    memoIdentity = alarm.memoIdentity,
                    triggerAtUtcMs = alarm.triggerAtUtcMs,
                    isCatchUp = alarm.isCatchUp,
                )
            },
            droppedCount = plan.droppedCount.toInt(),
            workspaceGeneration = plan.workspaceGeneration,
        )
    }

    override fun snoozeReminder(opaqueId: String, interval: ReminderInterval) = withEngineFailureConversion {
        session.sessionSnoozeReminder(opaqueId, interval.toNativeSnoozeInterval())
    }

    override fun recoverReminderSnooze() = withEngineFailureConversion { session.sessionRecoverReminderSnooze() }

    override fun createMemo(request: StoreMemoCreate, onAccepted: (String) -> Unit): StoreCreatedMemo {
        val observer = CreateObserver(invalidation, onAccepted)
        val result = try {
            withEngineFailureConversion {
                session.sessionCreateMemo(
                    SessionCreateMemoRequest(
                        operationId = request.operationId,
                        relativePath = null,
                        timeToken = null,
                        content = request.content,
                        expectedDocumentFingerprint = null,
                        pinned = false,
                        pendingPromotes = request.pendingPromotes.sessionPlans(request.operationId),
                        chronologyEpochMs = request.chronologyEpochMs,
                        dateFormat = request.dateFormat,
                        timestampFormat = request.timestampFormat,
                    ),
                    observer,
                )
            }.also { invalidation.publish(it.toStoreCommit()) }
        } catch (failure: Exception) {
            observer.notification.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        return StoreCreatedMemo(result.memoId, observer.notification)
    }

    /** A failure must never unwind across JNI or suppress a later withdrawal. */
    private class CreateObserver(
        private val invalidation: StoreInvalidationBus,
        private val onAccepted: (String) -> Unit,
    ) : com.lomo.nativebridge.MemoCreateObserver {
        @Volatile
        var notification = Result.success(Unit)
            private set

        override fun accepted(publication: NativeCommit) = deliver {
            invalidation.publish(publication.toStoreCommit())
            onAccepted(publication.memoId)
        }

        override fun withdrawn(publication: NativeCommit) = deliver {
            invalidation.publish(publication.toStoreCommit())
        }

        private inline fun deliver(block: () -> Unit) {
            val outcome = runCatching(block)
            val first = notification.exceptionOrNull()
            if (first == null) notification = outcome else outcome.exceptionOrNull()?.let(first::addSuppressed)
        }
    }

    private inline fun publish(write: () -> NativeCommit) {
        invalidation.publish(withEngineFailureConversion { write() }.toStoreCommit())
    }

    override fun updateMemo(
        operationId: String,
        version: EditBaseline,
        content: String,
        pendingPromotes: List<MediaPromotePlan>,
    ) = publish {
        session.sessionUpdateMemo(
            SessionUpdateMemoRequest(
                operationId,
                version.toNativeVersion(),
                content,
                pendingPromotes.sessionPlans(operationId),
            ),
        )
    }

    override fun deleteMemo(operationId: String, version: EditBaseline) = publish {
        session.sessionDeleteMemo(SessionMemoRequest(operationId, version.toNativeVersion()))
    }

    override fun setPinned(operationId: String, memoId: String, pinned: Boolean) = publish {
        session.sessionPinMemo(SessionPinMemoRequest(operationId, memoId, pinned))
    }

    override fun restoreRevision(operationId: String, version: EditBaseline, recordId: String) = publish {
        session.sessionRestoreRevision(SessionRestoreRevisionRequest(operationId, version.toNativeVersion(), recordId))
    }

    override fun restoreMemo(operationId: String, version: EditBaseline) = publish {
        session.sessionRestoreMemo(SessionMemoRequest(operationId, version.toNativeVersion()))
    }

    override fun deletePermanently(operationId: String, version: EditBaseline) = publish {
        session.sessionPermanentlyDeleteMemo(SessionMemoRequest(operationId, version.toNativeVersion()))
    }

    private fun List<MediaPromotePlan>.sessionPlans(operationId: String): List<BridgePromotePlan> = map { plan ->
        val planOp = plan.operationId.trim()
        require(planOp.isNotEmpty()) {
            "pendingPromote.operationId must be non-blank (D4; never mint UUID)"
        }
        require(planOp == operationId) {
            "pendingPromote.operationId must match memo command operationId (D4)"
        }
        BridgePromotePlan(
            operationId = planOp,
            staged =
            BridgeStaged(
                digest = plan.staged.digest,
                size = plan.staged.size.toULong(),
                mime = plan.staged.mime,
                stagingPath = plan.staged.stagingPath,
                humanNameHint = plan.staged.humanNameHint,
                suggestedFinalRelativePath = plan.staged.suggestedFinalRelativePath,
            ),
            finalRelativePath = plan.finalRelativePath,
        )
    }

    override fun emptyTrash(operationId: String, isCancelled: () -> Boolean): StoreEmptyTrashResult {
        require(operationId.isNotBlank()) { "empty trash operationId must be non-blank" }
        val result =
            withEngineFailureConversion {
                session.sessionEmptyTrash(
                    operationId = operationId,
                    cancellation = ForwardingEmptyTrashCancellation(isCancelled),
                )
            }
        val deleted = result.batches.flatMap { batch ->
            require(batch.deleted.isNotEmpty()) { "Store batch commit must delete at least one memo" }
            invalidation.publish(
                StoreCommit(
                    coreRevision = batch.coreRevision.toStoreLong("core_revision"),
                    eventSequence = batch.eventSequence.toStoreLong("event_sequence"),
                    scopes = batch.scopes.map { it.toStoreInvalidationScope() },
                    idempotentReplay = batch.idempotentReplay,
                ),
            )
            batch.deleted.map { StoreMemoDeletedMemo(it.memoId, it.reminderIds) }
        }
        return StoreEmptyTrashResult(
            deleted = deleted,
            cancelled = result.cancelled,
            failure = result.failure?.toEngineCommandFailure(),
        )
    }

    private class ForwardingEmptyTrashCancellation(private val cancellationRequested: () -> Boolean) :
        com.lomo.nativebridge.EmptyTrashCancellation {
        override fun isCancelled(): Boolean = cancellationRequested()
    }

    override fun mutateReminder(
        operationId: String,
        memoId: String,
        reminderId: String,
        mutation: ReminderTokenMutationKind,
    ): Boolean {
        val receipt = withEngineFailureConversion {
            session.sessionMutateReminder(SessionReminderAction(operationId, memoId, reminderId, mutation))
        } ?: return false
        invalidation.publish(receipt.toStoreCommit())
        return true
    }

    override fun startRebuild(batchSize: Int) {
        val result = withEngineFailureConversion { bridge.startRebuild(batchSize.toUInt()) }
        if (result.rewritten) {
            invalidation.publishRebuild(result.highWaterRevision.toStoreLong("high_water_revision"))
        }
    }
}

private fun EditBaseline.toNativeVersion() = SessionMemoVersion(memoId, contentRevision.toULong(), fileFingerprint)

private fun StoreMemoQuery.toNativeQuery() = BridgeMemoQuery(
    searchText = searchText,
    filters = filters.toNativeFilters(),
    sort = sort.toNativeSort(),
    boundary = boundary?.let { BridgeMemoQueryBoundary(it.isPinned, it.primarySortMs, it.createdAtMs, it.memoId) },
)

internal fun NativeCommit.toStoreCommit(): StoreCommit = StoreCommit(
    coreRevision = coreRevision.toStoreLong("core_revision"),
    eventSequence = eventSequence.toStoreLong("event_sequence"),
    scopes = scopes.map { it.toStoreInvalidationScope() },
    idempotentReplay = idempotentReplay,
)

internal fun com.lomo.nativebridge.StoreInvalidationScope.toStoreInvalidationScope(): StoreInvalidationScope =
    when (this) {
        com.lomo.nativebridge.StoreInvalidationScope.MEMO_LIST -> StoreInvalidationScope.MemoList
        com.lomo.nativebridge.StoreInvalidationScope.SEARCH -> StoreInvalidationScope.Search
        com.lomo.nativebridge.StoreInvalidationScope.TRASH -> StoreInvalidationScope.Trash
        com.lomo.nativebridge.StoreInvalidationScope.PIN -> StoreInvalidationScope.Pin
        com.lomo.nativebridge.StoreInvalidationScope.TAGS -> StoreInvalidationScope.Tags
        com.lomo.nativebridge.StoreInvalidationScope.STATS -> StoreInvalidationScope.Stats
        com.lomo.nativebridge.StoreInvalidationScope.REMINDER -> StoreInvalidationScope.Reminder
        com.lomo.nativebridge.StoreInvalidationScope.FULL -> StoreInvalidationScope.Full
    }

internal fun ULong.toStoreLong(field: String): Long {
    require(this <= Long.MAX_VALUE.toULong()) { "$field exceeds the Kotlin signed revision range" }
    return toLong()
}

internal fun StoreMemoSort.toNativeSort(): BridgeMemoSort = BridgeMemoSort(
    seed = seed,
    timeZone = timeZone,
    field =
    when (field) {
        StoreMemoSortField.CreatedAt -> BridgeMemoSortField.CREATED_AT
        StoreMemoSortField.UpdatedAt -> BridgeMemoSortField.UPDATED_AT
        StoreMemoSortField.ReviewMonth -> BridgeMemoSortField.REVIEW_MONTH
        StoreMemoSortField.ReviewRandom -> BridgeMemoSortField.REVIEW_RANDOM
    },
    direction =
    when (direction) {
        StoreSortDirection.Ascending -> BridgeSortDirection.ASCENDING
        StoreSortDirection.Descending -> BridgeSortDirection.DESCENDING
    },
)

private fun Long.toSidebarCount(field: String): Int {
    require(this in 0..Int.MAX_VALUE.toLong()) { "$field is outside the Kotlin count range" }
    return toInt()
}
