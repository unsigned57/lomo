package com.lomo.domain.model

/** Only the history owner can interpret or validate this continuation. */
@JvmInline
value class MemoRevisionCursor(val encoded: String)

data class MemoRevisionPage(val items: List<MemoRevision>, val nextCursor: MemoRevisionCursor?) {
    val hasMore: Boolean
        get() = nextCursor != null
}
