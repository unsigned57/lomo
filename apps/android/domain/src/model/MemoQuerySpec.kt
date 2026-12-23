package com.lomo.domain.model

/** The same normalized filter drives paging and the position of a revealed memo. */
@ConsistentCopyVisibility
data class MemoQuerySpec private constructor(val normalizedQueryText: String, val filter: MemoListFilter) {
    companion object {
        fun fromFilter(queryText: String = "", filter: MemoListFilter = MemoListFilter()): MemoQuerySpec {
            val start = filter.startDate
            val end = filter.endDate
            val ordered = if (start != null && end != null && start > end) {
                filter.copy(startDate = end, endDate = start)
            } else {
                filter
            }
            return MemoQuerySpec(queryText.trim(), ordered)
        }
    }
}
