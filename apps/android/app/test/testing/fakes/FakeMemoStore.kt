package com.lomo.app.testing.fakes

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoStatistics
import com.lomo.domain.model.MemoTagCount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class FakeMemoStore(
    initialActive: List<Memo> = emptyList(),
    initialDeleted: List<Memo> = emptyList(),
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    private val activeMemos = MutableStateFlow(initialActive)
    private val deletedMemos = MutableStateFlow(initialDeleted)
    private val syncing = MutableStateFlow(false)

    var workspaceRefreshes = 0
        private set
    val mainListPageLoads = mutableListOf<Int>()
    val mainPages = mutableMapOf<MemoListFilter, List<Memo>>()

    fun setActiveMemos(memos: List<Memo>) {
        activeMemos.value = memos
    }

    fun setDeletedMemos(memos: List<Memo>) {
        deletedMemos.value = memos
    }

    fun setSyncing(value: Boolean) {
        syncing.value = value
    }

    fun currentActiveMemos(): List<Memo> = activeMemos.value

    fun currentDeletedMemos(): List<Memo> = deletedMemos.value

    internal suspend fun recentActiveMemos(limit: Int): List<Memo> =
        activeMemos.value.sortedByDescending(Memo::timestamp).take(limit)

    internal fun activeMemoCount(): Int = activeMemos.value.size

    internal fun findActiveMemoById(id: String): Memo? = activeMemos.value.find { it.id == id }

    internal suspend fun rankInMainListQuery(spec: MemoQuerySpec, id: String): Int? =
        rows(spec).indexOfFirst { memo -> memo.id == id }.takeIf { it >= 0 }

    internal fun reanchorMainListToIdentity(id: String) {
        lastReanchoredMainListIdentity = id
    }

    var lastReanchoredMainListIdentity: String? = null
        private set

    private fun rows(spec: MemoQuerySpec): List<Memo> =
        if (mainPages.isEmpty()) activeMemos.value else mainPages.getValue(spec.filter)

    internal fun mainListPagingSourceFor(spec: MemoQuerySpec): PagingSource<String, Memo> =
        FixturePages(rows(spec), onRead = mainListPageLoads::add)

    internal fun galleryPagingSource(): PagingSource<String, com.lomo.domain.model.GalleryMemo> = FixturePages(
        activeMemos.value
            .filter { it.imageUrls.isNotEmpty() }
            .map { memo ->
                com.lomo.domain.model.GalleryMemo(
                    id = memo.id,
                    timestamp = memo.timestamp,
                    updatedAt = memo.updatedAt,
                    dateKey = memo.dateKey,
                    timePart = memo.timePart,
                    imageUrls = memo.imageUrls,
                    isPinned = memo.isPinned,
                    contentRevision = memo.contentRevision,
                    fileFingerprint = memo.fileFingerprint,
                )
            },
    )

    internal fun observeSyncing(): Flow<Boolean> = syncing.asStateFlow()

    var refreshMemosFailure: Throwable? = null
    var refreshMemosGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    internal suspend fun recordMemoRefresh() {
        refreshMemosFailure?.let { throw it }
        workspaceRefreshes += 1
        refreshMemosGate?.await()
    }

    internal suspend fun addSavedMemo(content: String, timestamp: Long): Memo {
        val memo =
            Memo(
                id = timestamp.toString(),
                timestamp = timestamp,
                content = content,
                rawContent = content,
                dateKey = Instant.ofEpochMilli(timestamp).atZone(zoneId).toLocalDate().toString(),
                localDate = Instant.ofEpochMilli(timestamp).atZone(zoneId).toLocalDate(),
            )
        activeMemos.value = activeMemos.value + memo
        return memo
    }

    var deleteMemoFailure: Throwable? = null
    var updateMemoFailure: Throwable? = null
    val restoredRevisionRequests = mutableListOf<RestoredRevisionRequest>()

    internal suspend fun replaceMemoContent(memo: Memo, newContent: String) {
        updateMemoFailure?.let { throw it }
        activeMemos.value =
            activeMemos.value.map { existing ->
                if (existing.id == memo.id) existing.copy(content = newContent, rawContent = newContent) else existing
            }
    }

    internal suspend fun moveMemoToDeleted(memo: Memo) {
        deleteMemoFailure?.let { throw it }
        activeMemos.value = activeMemos.value.filterNot { it.id == memo.id }
        deletedMemos.value = deletedMemos.value + memo.copy(isDeleted = true)
    }

    internal suspend fun restoreMemoRevision(currentMemo: Memo, revision: MemoRevision) {
        restoredRevisionRequests += RestoredRevisionRequest(currentMemo = currentMemo, revision = revision)
    }

    var setMemoPinnedFailure: Throwable? = null

    internal suspend fun updateMemoPinned(memoId: String, pinned: Boolean) {
        setMemoPinnedFailure?.let { throw it }
        activeMemos.value =
            activeMemos.value.map { memo -> if (memo.id == memoId) memo.copy(isPinned = pinned) else memo }
    }

    internal fun observeMemoCount(): Flow<Int> = activeMemos.map { it.size }

    internal fun observeMemoCountByDate(): Flow<Map<LocalDate, Int>> =
        activeMemos.map { memos -> memos.mapNotNull(Memo::localDate).groupingBy { it }.eachCount() }

    internal fun observeTagCounts(): Flow<List<MemoTagCount>> = activeMemos.map { memos ->
        memos
            .flatMap(Memo::tags)
            .groupingBy { it }
            .eachCount()
            .map { (tag, count) -> MemoTagCount(tag, count) }
    }

    internal fun computeMemoStatistics(zone: ZoneId, today: LocalDate): MemoStatistics =
        MemoStatistics.empty(today).copy(
            totalMemos = activeMemos.value.size,
            tagCounts = currentTagCounts(),
        )

    var deletePermanentlyOverride: (suspend (Memo) -> Unit)? = null
    var restoreMemoOverride: (suspend (Memo) -> Unit)? = null

    internal suspend fun restoreDeletedMemo(memo: Memo) {
        restoreMemoOverride?.invoke(memo) ?: run {
            deletedMemos.value = deletedMemos.value.filterNot { it.id == memo.id }
            activeMemos.value = activeMemos.value + memo.copy(isDeleted = false)
        }
    }

    internal suspend fun removeDeletedMemoPermanently(memo: Memo) {
        deletePermanentlyOverride?.invoke(memo) ?: run {
            deletedMemos.value = deletedMemos.value.filterNot { it.id == memo.id }
        }
    }

    data class RestoredRevisionRequest(val currentMemo: Memo, val revision: MemoRevision)

    internal suspend fun removeAllDeletedMemos() {
        deletedMemos.value = emptyList()
    }

    private fun currentTagCounts(): List<MemoTagCount> = activeMemos.value
        .flatMap(Memo::tags)
        .groupingBy { tag -> tag }
        .eachCount()
        .map { (tag, count) -> MemoTagCount(name = tag, count = count) }
}

private class FixturePages<T : Any>(private val rows: List<T>, private val onRead: (Int) -> Unit = {}) :
    PagingSource<String, T>() {
    override fun getRefreshKey(state: PagingState<String, T>): String? = null

    override suspend fun load(params: LoadParams<String>): LoadResult<String, T> {
        onRead(params.loadSize)
        val start = params.key?.toInt() ?: 0
        val end = minOf(start + params.loadSize, rows.size)
        return LoadResult.Page(
            data = rows.subList(start, end),
            prevKey = null,
            nextKey = if (end < rows.size) end.toString() else null,
            itemsBefore = start,
            itemsAfter = rows.size - end,
        )
    }
}
