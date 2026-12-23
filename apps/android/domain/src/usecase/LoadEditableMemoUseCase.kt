package com.lomo.domain.usecase

import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EditableMemoSnapshot
import com.lomo.domain.model.MemoEditSession
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoEditDraftRepository
import com.lomo.domain.repository.MemoLookup

class LoadEditableMemoUseCase(
    private val notes: MemoLookup,
    private val drafts: MemoEditDraftRepository,
    private val media: MediaRepository,
) {
    suspend operator fun invoke(memoId: String): MemoEditSession {
        val memo = checkNotNull(notes.getMemoById(memoId)) { "Memo is no longer available" }
        check(memo.id == memoId) { "The loaded memo does not match the edit target" }
        val snapshot = EditableMemoSnapshot.fromFullSnapshot(memo)
        val draft = drafts.read()
        if (draft != null) {
            if (draft.matchesBaseline(snapshot.baseline)) {
                return MemoEditSession(snapshot, draft.draftId, draft.content)
            }
            drafts.clear(draft.memoId)
            media.releaseDraftLeases(draft.draftId)
        }
        return MemoEditSession(snapshot, DraftId.mint())
    }
}
