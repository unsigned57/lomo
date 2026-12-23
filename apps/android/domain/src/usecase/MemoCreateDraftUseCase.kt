package com.lomo.domain.usecase

import com.lomo.domain.model.DraftId
import com.lomo.domain.model.MemoCreateDraft
import com.lomo.domain.repository.MemoCreateDraftRepository

/** Restored content and all staged attachments share one durable owner. */
class MemoCreateDraftUseCase(private val repository: MemoCreateDraftRepository) {
    suspend fun read(): MemoCreateDraft? = repository.read()

    suspend fun save(draftId: DraftId, content: String) {
        if (content.isEmpty()) {
            repository.clear()
        } else {
            repository.write(MemoCreateDraft(draftId, content))
        }
    }
}
