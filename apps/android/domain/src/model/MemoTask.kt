package com.lomo.domain.model

import com.lomo.domain.model.markdown.MarkdownSourceSpan

/** Only a marker from this exact committed version may be changed. */
data class MemoTaskTarget(
    val memoId: String,
    val contentRevision: Long,
    val fileFingerprint: String,
    val actionSpan: MarkdownSourceSpan,
) {
    init {
        require(memoId.isNotBlank() && contentRevision > 0 && fileFingerprint.isNotBlank()) {
            "A task requires a committed memo version"
        }
        require(actionSpan.startByte < actionSpan.endByte) { "An empty range cannot address a checkbox" }
    }
}

/** The source line is for display. Writes use the marker supplied by the Markdown engine. */
data class MemoTask(
    val target: MemoTaskTarget,
    val lineIndex: Int,
    val done: Boolean,
    val text: String,
    val sourcePath: String,
) {
    val memoId: String get() = target.memoId

    init {
        require(lineIndex >= 0) { "task lineIndex must be non-negative" }
        require(sourcePath.isNotBlank()) { "task sourcePath must be non-blank" }
    }
}
