package com.lomo.app.feature.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.paging.compose.LazyPagingItems
import com.lomo.ui.component.common.uniqueMemoListRenderKeys
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toPersistentList

internal fun memoListItemKey(
    index: Int,
    visiblePagedMemoStartIndex: Int,
    visiblePagedMemos: List<MemoUiModel>,
    pagedMemos: LazyPagingItems<MemoUiModel>,
): String = memoListItemAt(
    index = index,
    visiblePagedMemoStartIndex = visiblePagedMemoStartIndex,
    visiblePagedMemos = visiblePagedMemos,
    pagedMemos = pagedMemos,
)?.run { memo.id }
    ?: "$PAGING_PLACEHOLDER_KEY_PREFIX$index"

internal fun memoListItemContentType(
    index: Int,
    visiblePagedMemoStartIndex: Int,
    visiblePagedMemos: List<MemoUiModel>,
    pagedMemos: LazyPagingItems<MemoUiModel>,
): String = memoListItemAt(
    index = index,
    visiblePagedMemoStartIndex = visiblePagedMemoStartIndex,
    visiblePagedMemos = visiblePagedMemos,
    pagedMemos = pagedMemos,
)?.memoListItemContentBucket
    ?: "memo-placeholder"

internal fun memoListItemAt(
    index: Int,
    visiblePagedMemoStartIndex: Int,
    visiblePagedMemos: List<MemoUiModel>,
    pagedMemos: LazyPagingItems<MemoUiModel>,
): MemoUiModel? = visiblePagedMemos.getOrNull(index - visiblePagedMemoStartIndex)
    ?: if (index < pagedMemos.itemCount) pagedMemos.peek(index) else null

internal data class MemoListRenderKeyWindow(val startIndex: Int, val keys: ImmutableList<String>) {
    fun keyAt(index: Int): String = keys.getOrNull(index - startIndex) ?: "$PAGING_PLACEHOLDER_KEY_PREFIX$index"
}

internal fun memoListRenderKeyWindow(startIndex: Int, windowItemKeys: List<String>): MemoListRenderKeyWindow {
    require(startIndex >= 0) { "startIndex must be non-negative" }
    return MemoListRenderKeyWindow(
        startIndex = startIndex,
        keys = uniqueMemoListRenderKeys(windowItemKeys).toPersistentList(),
    )
}

internal fun materializedMemoListItemCount(placeholdersBefore: Int, loadedCount: Int): Int {
    require(placeholdersBefore >= 0) { "placeholdersBefore must be non-negative" }
    require(loadedCount >= 0) { "loadedCount must be non-negative" }
    return placeholdersBefore + loadedCount
}

/**
 * Unique LazyColumn keys for the materialized window. Unloaded ranks stay formulaic so a
 * placeholder-backed `itemCount` never allocates an O(library) key list.
 */
@Composable
internal fun rememberMemoListRenderKeys(
    visiblePagedMemoStartIndex: Int,
    visiblePagedMemos: List<MemoUiModel>,
    pagedMemos: LazyPagingItems<MemoUiModel>,
): MemoListRenderKeyWindow = remember(visiblePagedMemos, visiblePagedMemoStartIndex, pagedMemos.itemSnapshotList) {
    memoListRenderKeyWindow(
        startIndex = visiblePagedMemoStartIndex,
        windowItemKeys =
        List(visiblePagedMemos.size) { offset ->
            memoListItemKey(
                index = visiblePagedMemoStartIndex + offset,
                visiblePagedMemoStartIndex = visiblePagedMemoStartIndex,
                visiblePagedMemos = visiblePagedMemos,
                pagedMemos = pagedMemos,
            )
        },
    )
}

/**
 * Materialized paging window handed to the list. The item list is consumed as a read-only view —
 * Paging's snapshot list is already a detached copy, so copying it again per generation would make
 * every page append O(loaded).
 */
internal data class MemoListLoadedSnapshot<T>(val startIndex: Int, val memos: List<T>)
