package com.lomo.domain.testing.fakes

import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoCreateAttempt
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoUpdateAttempt
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.WorkspaceStateResolver

class FakeMemoMutationRepository(initial: List<Memo> = emptyList()) :
    MemoMutationRepository,
    WorkspaceStateResolver {
    val memos = initial.toMutableList()
    var refreshMemosCallCount = 0
        private set

    override suspend fun refreshMemos() {
        refreshMemosCallCount++
    }

    override suspend fun saveMemo(attempt: MemoCreateAttempt, onAccepted: (String) -> Unit): Memo {
        val memo = Memo(
            id = "saved-${memos.size}",
            timestamp = attempt.timestampMillis,
            content = attempt.content,
            rawContent = attempt.content,
            dateKey = "2026_03_24",
        )
        onAccepted(memo.id)
        memos += memo
        return memo
    }

    override suspend fun updateMemo(attempt: MemoUpdateAttempt) {
        val index = memos.indexOf(attempt.snapshot.memo)
        check(index >= 0) { "edited snapshot no longer exists" }
        memos[index] = memos[index].copy(content = attempt.content, rawContent = attempt.content)
    }

    override suspend fun deleteMemo(memo: Memo, operationId: MemoOperationId) {
        check(memos.remove(memo))
    }

    override suspend fun restoreMemoRevision(currentMemo: Memo, revision: MemoRevision, operationId: MemoOperationId) =
        error("unexpected history restore")

    override suspend fun setMemoPinned(memoId: String, pinned: Boolean, operationId: MemoOperationId) =
        error("unexpected pin change")
}
