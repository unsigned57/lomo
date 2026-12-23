package com.lomo.domain.repository

@JvmInline
value class MemoReferenceLink(val target: String)

data class MemoReferencePage(val ids: List<String>, val total: Int)

data class MemoReferenceRequest(
    val targetId: String,
    val editorId: String? = null,
    val quote: Boolean,
    val selection: String? = null,
)

interface MemoReferenceRepository {
    suspend fun formatReference(request: MemoReferenceRequest): String

    /** No link requests incoming sources. A link requests its possible targets. */
    suspend fun references(memoId: String, link: MemoReferenceLink?, offset: Int): MemoReferencePage
}
