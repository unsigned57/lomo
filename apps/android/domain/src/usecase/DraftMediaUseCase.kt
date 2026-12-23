package com.lomo.domain.usecase

import com.lomo.domain.model.DraftId
import com.lomo.domain.model.DraftMediaReconciliation
import com.lomo.domain.model.RecoverableDraftFailure
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MediaRepository
import kotlinx.coroutines.flow.first

/** Only the durable ledger can determine the attachments that belong to a recovered draft. */
class DraftMediaUseCase(
    private val mediaRepository: MediaRepository,
    private val engineReadinessRepository: EngineReadinessRepository,
) {
    suspend fun reconcile(draftId: DraftId): DraftMediaReconciliation {
        engineReadinessRepository.mount.first { it.admitsProjectionReads }
        val reconciliation = mediaRepository.reconcileDraftMedia(draftId)
        val missing = reconciliation.missing
        if (missing.isNotEmpty()) {
            throw RecoverableDraftFailure(missing.map { it.relativePath })
        }
        return reconciliation
    }

    suspend fun discard(draftId: DraftId) = mediaRepository.releaseDraftLeases(draftId)
}
