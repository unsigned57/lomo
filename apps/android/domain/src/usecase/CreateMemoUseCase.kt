package com.lomo.domain.usecase

import com.lomo.domain.model.Memo
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.WorkspaceMutationLease

/**
 * Creates one memo as a single admitted workspace mutation.
 *
 * Root selection, validation and save share one admission so a workspace switch cannot land between
 * validating against one workspace and saving into another. The lease is the only write gate here;
 * readiness is not re-checked separately, so this use case cannot drift from the owning boundary.
 */
class CreateMemoUseCase(
    private val memoRepository: MemoMutationRepository,
    private val directories: DirectorySettingsRepository,
    private val workspaceMutationLease: WorkspaceMutationLease,
) {
    /** [onAccepted] observes the engine's admission ahead of durability; see [MemoMutationRepository.saveMemo]. */
    suspend operator fun invoke(
        attempt: com.lomo.domain.model.MemoCreateAttempt,
        onAccepted: (memoId: String) -> Unit,
    ): Memo = workspaceMutationLease.withWrite {
        checkNotNull(directories.currentRootLocation()) {
            "Please select a folder first"
        }
        requireSavableContent(attempt.content)
        memoRepository.saveMemo(attempt, onAccepted)
    }
}
