package com.lomo.domain.usecase

import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoTaskTarget
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.domain.repository.MemoTaskRepository

class ToggleMemoCheckboxUseCase(private val tasks: MemoTaskRepository) {
    suspend operator fun invoke(memo: Memo, actionSpan: MarkdownSourceSpan) {
        require(!memo.isPending && !memo.isDeleted) { "A checkbox requires an active, committed memo" }
        tasks.toggleTask(
            MemoTaskTarget(
                memo.id,
                requireNotNull(memo.contentRevision) { "The rendered memo has no revision" },
                requireNotNull(memo.fileFingerprint) { "The rendered memo has no source fingerprint" },
                actionSpan,
            ),
        )
    }
}
