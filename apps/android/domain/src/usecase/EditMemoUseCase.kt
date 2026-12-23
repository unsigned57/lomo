package com.lomo.domain.usecase

import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoConstraints
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoUpdateAttempt
import com.lomo.domain.repository.MemoMutationRepository

/** Retrying an action must preserve the operation and, where applicable, its original revision. */
class EditMemoUseCase(private val repository: MemoMutationRepository) {
    suspend fun update(attempt: MemoUpdateAttempt) {
        requireSavableContent(attempt.content)
        repository.updateMemo(attempt)
    }

    suspend fun delete(memo: Memo, operationId: MemoOperationId) = repository.deleteMemo(memo, operationId)

    suspend fun setPinned(memoId: String, pinned: Boolean, operationId: MemoOperationId) =
        repository.setMemoPinned(memoId, pinned, operationId)
}

class MemoValidationException(message: String) : IllegalArgumentException(message)

/** Drafts can be empty. A save cannot turn an empty edit into a deletion. */
internal fun requireSavableContent(content: String) {
    if (content.isBlank()) throw MemoValidationException("Cannot save empty memo")
    if (content.length > MemoConstraints.MAX_MEMO_LENGTH) {
        throw MemoValidationException("Content exceeds limit of ${MemoConstraints.MAX_MEMO_LENGTH} characters")
    }
}
