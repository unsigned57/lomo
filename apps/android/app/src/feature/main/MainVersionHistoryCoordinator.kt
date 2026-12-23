package com.lomo.app.feature.main

import com.lomo.app.feature.common.newMemoOperationId
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoRevisionCursor
import com.lomo.domain.repository.MemoVersionRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface MainVersionHistoryState {
    data object Hidden : MainVersionHistoryState

    class Loading(val memoId: String) : MainVersionHistoryState

    data class Loaded(
        val memo: Memo,
        val versions: List<MemoRevision>,
        val nextCursor: MemoRevisionCursor?,
        val isLoadingMore: Boolean = false,
        val restoringRevisionId: String? = null,
    ) : MainVersionHistoryState {
        val isRestoring: Boolean get() = restoringRevisionId != null
        val hasMore: Boolean
            get() = nextCursor != null
    }
}

class MainVersionHistoryCoordinator(
    private val history: MemoVersionRepository,
    private val restoreRevision: suspend (Memo, MemoRevision, MemoOperationId) -> Unit,
) {
    private val _state = MutableStateFlow<MainVersionHistoryState>(MainVersionHistoryState.Hidden)
    val state: StateFlow<MainVersionHistoryState> = _state.asStateFlow()

    suspend fun load(memo: Memo) {
        val loading = MainVersionHistoryState.Loading(memo.id)
        _state.value = loading
        try {
            val page = history.listMemoRevisions(memo, null, PAGE_SIZE)
            _state.compareAndSet(loading, MainVersionHistoryState.Loaded(memo, page.items, page.nextCursor))
        } finally {
            _state.compareAndSet(loading, MainVersionHistoryState.Hidden)
        }
    }

    suspend fun loadMore() {
        val current = state.value as? MainVersionHistoryState.Loaded ?: return
        val cursor = current.nextCursor ?: return
        if (current.isLoadingMore || current.isRestoring) return
        val loading = current.copy(isLoadingMore = true)
        if (!_state.compareAndSet(current, loading)) return
        try {
            val page = history.listMemoRevisions(current.memo, cursor, PAGE_SIZE)
            val updated = current.copy(
                versions = (current.versions + page.items).takeLast(MAX_LOADED_VERSION_HISTORY),
                nextCursor = page.nextCursor,
            )
            _state.compareAndSet(loading, updated)
        } finally {
            _state.compareAndSet(loading, current)
        }
    }

    suspend fun restore(memo: Memo, version: MemoRevision) {
        val current = state.value as? MainVersionHistoryState.Loaded ?: return
        if (current.isRestoring || current.isLoadingMore || version.isCurrent) return
        if (current.memo.id != memo.id || version !in current.versions) return
        val restoring = current.copy(restoringRevisionId = version.revisionId)
        if (!_state.compareAndSet(current, restoring)) return
        try {
            restoreRevision(current.memo, version, newMemoOperationId())
            _state.compareAndSet(restoring, MainVersionHistoryState.Hidden)
        } finally {
            _state.compareAndSet(restoring, current)
        }
    }

    fun hide() {
        _state.value = MainVersionHistoryState.Hidden
    }

    private companion object {
        const val PAGE_SIZE = 20
        const val MAX_LOADED_VERSION_HISTORY = 100
    }
}
