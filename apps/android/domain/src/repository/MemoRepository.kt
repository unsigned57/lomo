package com.lomo.domain.repository

import androidx.paging.PagingSource
import com.lomo.domain.model.DailyReviewCandidatePage
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoProjectionPublication
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.MemoStatistics
import com.lomo.domain.model.MemoTagCount
import com.lomo.domain.model.MemoTask
import com.lomo.domain.model.TagSelection
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.time.ZoneId

/**
 * Read-side list access that can serve bounded memo pages without full-list fallbacks.
 */
interface MemoListQueryRepository {
    /** Returns a Rust-cursor-backed source; each load transfers one bounded gallery page. */
    fun getGalleryItemsPagingSource(): PagingSource<String, GalleryMemo>

    suspend fun getRecentMemos(limit: Int): List<Memo>

    suspend fun getMemoCount(): Int

    /**
     * Emits the durable stamp when the derived list projection accepts a new publication.
     * Non-paging observers collect this instead of commanding a refresh from a mutation site.
     */
    fun observeListProjection(): Flow<MemoProjectionPublication>
}

interface DailyReviewCandidateRepository {
    /** Rust owns filters, month/random ordering and query-coupled bounded cursors. */
    suspend fun getDailyReviewPage(
        options: com.lomo.domain.model.DailyReviewOptions,
        seed: Long,
        cursor: String?,
        limit: Int,
    ): DailyReviewCandidatePage
}

interface MainListQueryRepository {
    fun getMainListPagingSource(spec: MemoQuerySpec): PagingSource<String, Memo>

    /**
     * Returns the zero-based rank of [id] in the repository's default main-list ordering.
     * Missing or filtered-out identities return null; they must not be reported as head.
     */
    suspend fun rankInDefaultMainList(id: String): Int?

    /**
     * Returns the zero-based rank of [id] under [spec] evaluated by the owning query engine.
     * Null means the memo is not a member of the spec's result; any rank above zero means the
     * memo is a member but cannot be the list head under the spec's ordering.
     */
    suspend fun rankInMainListQuery(spec: MemoQuerySpec, id: String): Int?

    /**
     * Reanchors the live main-list paging source so the next refresh starts at [id].
     * No-op when no main-list source is registered.
     */
    fun reanchorMainListToIdentity(id: String)

    /**
     * Returns one memo by id without forcing callers to reload the whole list.
     */
    suspend fun getMemoById(id: String): Memo?

    fun isSyncing(): Flow<Boolean>
}

interface MemoQueryRepository :
    MemoListQueryRepository,
    DailyReviewCandidateRepository,
    MainListQueryRepository

interface MemoMutationRepository {
    suspend fun refreshMemos()

    /**
     * Durably creates a memo. [onAccepted] runs once, before durable I/O, when the engine admits
     * the create and its pending row becomes queryable under the returned memo id; a commit that
     * then fails withdraws that row and throws.
     */
    suspend fun saveMemo(attempt: com.lomo.domain.model.MemoCreateAttempt, onAccepted: (memoId: String) -> Unit): Memo

    suspend fun updateMemo(attempt: com.lomo.domain.model.MemoUpdateAttempt)

    suspend fun deleteMemo(memo: Memo, operationId: MemoOperationId)

    suspend fun restoreMemoRevision(currentMemo: Memo, revision: MemoRevision, operationId: MemoOperationId)

    suspend fun setMemoPinned(memoId: String, pinned: Boolean, operationId: MemoOperationId)
}

interface MemoSearchRepository {
    fun getMemosByTagPagingSource(selection: TagSelection): PagingSource<String, Memo>

    fun searchPagingSource(query: String, mode: MemoSearchMode, filter: MemoListFilter): PagingSource<String, Memo>

    suspend fun warmupSearchIndex()
}

interface MemoStatisticsRepository {
    suspend fun getMemoStatistics(zone: ZoneId, today: LocalDate, recentDays: Int? = null): MemoStatistics

    fun observeMemoStatistics(zone: ZoneId, today: LocalDate): Flow<MemoStatistics>

    fun getMemoCountFlow(): Flow<Int>

    fun getSidebarStatisticsFlow(): Flow<com.lomo.domain.model.MemoSidebarStatistics>

    fun getMemoCountByDateFlow(): Flow<Map<String, Int>>

    fun getTagCountsFlow(): Flow<List<MemoTagCount>>

    fun getActiveDayCount(): Flow<Int>
}

interface MemoTrashRepository {
    fun getDeletedMemosPagingSource(): PagingSource<String, Memo>

    suspend fun restoreMemo(memo: Memo, operationId: MemoOperationId)

    suspend fun deletePermanently(memo: Memo, operationId: MemoOperationId)

    suspend fun clearTrash(operationId: MemoOperationId)
}

interface MemoTaskRepository {
    suspend fun listTasks(limit: Int? = null): List<MemoTask>

    suspend fun toggleTask(task: MemoTask, done: Boolean)
}
