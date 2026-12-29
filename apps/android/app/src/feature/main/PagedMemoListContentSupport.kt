package com.lomo.app.feature.main

import androidx.collection.MutableScatterSet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.paging.compose.LazyPagingItems
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentMapOf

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

internal fun materializedMemoListItemCount(placeholdersBefore: Int, loadedCount: Int): Int {
    require(placeholdersBefore >= 0) { "placeholdersBefore must be non-negative" }
    require(loadedCount >= 0) { "loadedCount must be non-negative" }
    return placeholdersBefore + loadedCount
}

private const val DUPLICATE_RENDER_KEY_MARKER = "\u0000dup-"

/**
 * Read IDs directly from Paging's detached snapshot. A page overlap can briefly repeat an ID.
 * Only those positions need a synthetic key, and unloaded ranks use the absolute position.
 */
@Composable
internal fun rememberMemoListItemKey(startIndex: Int, rows: List<MemoUiModel>): (Int) -> String {
    val seen = remember { MutableScatterSet<String>() }
    val duplicates = remember(rows) {
        var overrides = persistentMapOf<Int, String>()
        rows.forEachIndexed { offset, row ->
            val id = row.memo.id
            if (!seen.add(id)) {
                var candidate = "$id$DUPLICATE_RENDER_KEY_MARKER$offset"
                while (!seen.add(candidate)) candidate += DUPLICATE_RENDER_KEY_MARKER
                overrides = overrides.putting(offset, candidate)
            }
        }
        seen.clear()
        overrides
    }
    return remember(rows, startIndex, duplicates) {
        { index: Int ->
            val offset = index - startIndex
            if (offset !in rows.indices) {
                "$PAGING_PLACEHOLDER_KEY_PREFIX$index"
            } else {
                val id = rows[offset].memo.id
                if (duplicates.isEmpty()) id else duplicates[offset] ?: id
            }
        }
    }
}

/** Paging owns this detached, read-only list. Share the same storage across page consumers. */
internal class PagingSnapshotRows<T>(private val items: List<T>) :
    AbstractList<T>(),
    ImmutableList<T> {
    override val size: Int get() = items.size

    override fun get(index: Int): T = items[index]

    override fun subList(fromIndex: Int, toIndex: Int): ImmutableList<T> =
        PagingSnapshotRows(items.subList(fromIndex, toIndex))
}
