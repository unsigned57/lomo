package com.lomo.data.engine.store

import com.lomo.data.engine.media.MediaPromotePlan
import com.lomo.domain.model.EditBaseline
import com.lomo.nativebridge.ReminderTokenMutationKind

data class StoreMemoFilters(
    val tag: String? = null,
    val tagSubtree: Boolean = false,
    val dateFromInclusiveMs: Long? = null,
    val dateUntilExclusiveMs: Long? = null,
    val hasTodo: Boolean? = null,
    val hasAttachment: Boolean? = null,
    val hasUrl: Boolean? = null,
    val pinnedOnly: Boolean = false,
    val includeTrash: Boolean = false,
    val trashOnly: Boolean = false,
)

enum class StoreMemoSortField {
    CreatedAt,
    UpdatedAt,
    ReviewMonth,
    ReviewRandom,
}

enum class StoreSortDirection {
    Ascending,
    Descending,
}

data class StoreMemoSort(
    val field: StoreMemoSortField = StoreMemoSortField.CreatedAt,
    val direction: StoreSortDirection = StoreSortDirection.Descending,
    val seed: Long = 0L,
    val timeZone: String = "UTC",
)

/** Inclusive upper bound for a stable ordering window (used by Daily Review sessions). */
data class StoreMemoQueryBoundary(
    val isPinned: Boolean,
    val primarySortMs: Long,
    val createdAtMs: Long,
    val memoId: String,
)

data class StoreMemoQuery(
    val searchText: String? = null,
    val filters: StoreMemoFilters = StoreMemoFilters(),
    val sort: StoreMemoSort = StoreMemoSort(),
    val boundary: StoreMemoQueryBoundary? = null,
)

data class StorePageCursor(val encoded: String)

data class StoreMemoSummary(
    val memoId: String,
    val sourcePath: String,
    val fileFingerprint: String,
    val updatedAtMs: Long,
    val createdAtMs: Long,
    val hasTodo: Boolean,
    val hasUrl: Boolean,
    val hasAttachment: Boolean,
    val isPinned: Boolean,
    val isTrashed: Boolean,
    val bodyPreview: String,
    val contentRevision: Long,
    val rank: Double? = null,
    val tags: List<String> = emptyList(),
    val imageUrls: List<String> = emptyList(),
    val reminders: List<com.lomo.domain.model.ReminderMarker> = emptyList(),
    /** Published by a begun create whose durable commit has not landed yet. */
    val isPending: Boolean = false,
    /** Full-document character count from the store projection (UTF-16 code units). */
    val charCount: Long = 0,
    val backlinkCount: Int = 0,
    val timePart: String = "",
)

data class StoreMemoPage(
    val items: List<StoreMemoSummary>,
    val nextCursor: StorePageCursor?,
    val highWaterRevision: Long,
    val queryFingerprint: String,
    val prevCursor: StorePageCursor? = null,
    val itemsBefore: Long = 0,
    val itemsAfter: Long = 0,
)

data class StoreGalleryItem(
    val memoId: String,
    val sourcePath: String,
    val timePart: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val isPinned: Boolean,
    val contentRevision: Long,
    val fileFingerprint: String,
    val imageUrls: List<String>,
    val layoutBandId: String? = null,
    val primaryImageGeometry: com.lomo.domain.model.GalleryImageGeometry? = null,
)

data class StoreGalleryPage(
    val items: List<StoreGalleryItem>,
    val nextCursor: StorePageCursor?,
    val prevCursor: StorePageCursor? = null,
    val highWaterRevision: Long,
    val queryFingerprint: String,
)

data class StoreMemoSnapshot(val summary: StoreMemoSummary, val body: String)

/** Rust-owned projection domains attached to each committed store mutation. */
enum class StoreInvalidationScope {
    MemoList,
    Search,
    Trash,
    Pin,
    Tags,
    Stats,
    Reminder,
    Full,
}

data class StoreSidebarDateCount(val date: String, val count: Int)

data class StoreSidebarTagCount(val name: String, val count: Int)

data class StoreSidebarProjection(
    val schemaVersion: UInt,
    val memoCount: Int,
    val dateCounts: List<StoreSidebarDateCount>,
    val tagCounts: List<StoreSidebarTagCount>,
)

data class StoreCommit(
    val coreRevision: Long,
    val eventSequence: Long,
    val scopes: List<StoreInvalidationScope>,
    val idempotentReplay: Boolean,
)

data class StoreMemoDeletedMemo(val memoId: String, val reminderIds: List<String>)

/** Only committed removals are eligible for reminder cancellation, even on partial failure. */
data class StoreEmptyTrashResult(
    val deleted: List<StoreMemoDeletedMemo>,
    val cancelled: Boolean,
    val failure: com.lomo.domain.model.EngineCommandFailure? = null,
)

data class StoreMemoCreate(
    val operationId: String,
    val content: String,
    val pendingPromotes: List<MediaPromotePlan>,
    val chronologyEpochMs: Long?,
    val dateFormat: String,
    val timestampFormat: String,
) {
    init {
        require(operationId.isNotBlank()) { "A create requires the caller's operation id" }
    }
}

data class StorePlannedAlarm(
    /** Durable occurrence identity (`generation␟reminder␟triggerMs`) issued by the Rust plan. */
    val occurrenceId: String,
    val opaqueId: String,
    val memoIdentity: String,
    val triggerAtUtcMs: Long,
    val isCatchUp: Boolean,
)

data class StoreReminderPlan(
    val alarms: List<StorePlannedAlarm>,
    /**
     * Future alarms omitted because the Rust rolling window is full. Non-zero means the caller
     * must re-plan after the earliest in-window occurrence completes or is cancelled.
     */
    val droppedCount: Int,
    val workspaceGeneration: String,
)

/** Read-only projection capabilities. Keeping this seam separate prevents query consumers from
 * accidentally depending on mutation authority. */
interface StoreReadPort {
    fun queryMemos(
        query: StoreMemoQuery,
        cursor: StorePageCursor?,
        pageSize: Int,
        startMemoId: String? = null,
        backward: Boolean = false,
    ): StoreMemoPage

    fun queryGalleryPage(
        cursor: StorePageCursor?,
        pageSize: Int,
        startMemoId: String? = null,
        backward: Boolean = false,
    ): StoreGalleryPage

    fun getMemo(memoId: String): StoreMemoSnapshot?

    /** Counts the exact query predicate without transferring page rows. */
    fun queryCount(query: StoreMemoQuery): Long

    fun sidebarProjection(): StoreSidebarProjection

    /** Builds the bounded next-trigger/catch-up plan from Rust-owned reminder semantics. */
    fun queryReminderPlan(nowUtcMs: Long): StoreReminderPlan
}

/** A screen may have closed during admission even though the memo committed. */
data class StoreCreatedMemo(val id: String, val notification: Result<Unit> = Result.success(Unit))

interface StoreMemoCreator {
    /** Returns the durable identity. Acceptance may precede I/O and can be withdrawn. */
    fun createMemo(request: StoreMemoCreate, onAccepted: (String) -> Unit = {}): StoreCreatedMemo
}

/** Every edit carries the source version the caller saw. Pinning is an id-only intent. */
interface StoreWritePort : StoreMemoCreator {
    fun updateMemo(
        operationId: String,
        version: EditBaseline,
        content: String,
        pendingPromotes: List<MediaPromotePlan> = emptyList(),
    )

    fun deleteMemo(operationId: String, version: EditBaseline)

    fun setPinned(operationId: String, memoId: String, pinned: Boolean)

    fun restoreRevision(operationId: String, version: EditBaseline, recordId: String)

    fun restoreMemo(operationId: String, version: EditBaseline)

    fun deletePermanently(operationId: String, version: EditBaseline)

    /** Enumerates and permanently deletes the trash lane in bounded Rust batches. */
    fun emptyTrash(operationId: String, isCancelled: () -> Boolean = { false }): StoreEmptyTrashResult

    fun startRebuild(batchSize: Int)

    /** False when the alarm no longer addresses a pending reminder. */
    fun mutateReminder(
        operationId: String,
        memoId: String,
        reminderId: String,
        mutation: ReminderTokenMutationKind,
    ): Boolean

    /**
     * Writes one durable app-private snooze binding scoped to the workspace generation. The caller
     * supplies an owner-vocabulary [ReminderInterval] option; the deadline instant is computed on
     * the owner clock and durations outside the option set are unrepresentable.
     */
    fun snoozeReminder(opaqueId: String, interval: com.lomo.domain.model.ReminderInterval)

    /** Explicitly recovers corrupt durable snooze state (quarantine + fresh store). */
    fun recoverReminderSnooze()
}

/** Complete boundary retained for callers that need both read and write capabilities. */
interface StorePort :
    StoreReadPort,
    StoreWritePort
