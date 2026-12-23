package com.lomo.app.feature.main

import com.lomo.domain.model.DerivedIndexRebuildSummary
import com.lomo.domain.model.RecoveryDiagnosticReport
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.usecase.SwitchRootStorageUseCase
import com.lomo.domain.usecase.SyncAndRebuildUseCase

class MainWorkspaceCoordinator(
    private val syncAndRebuildUseCase: SyncAndRebuildUseCase,
    private val switchRootStorageUseCase: SwitchRootStorageUseCase,
    private val engineReadinessRepository: EngineReadinessRepository,
) {
    /**
     * The single published mount fact for the active engine session. Every UI/data consumer derives
     * read admission here instead of recombining readiness, location, authority and freshness.
     */
    val mount = engineReadinessRepository.mount

    /**
     * Explicit engine start for hosts that need the workspace. The Application never opens native
     * on behalf of ambient wakes (tile state reads, staged recording); an Activity entry requests
     * the engine here and the result settles through [mount].
     */
    suspend fun requestEngineStart(): com.lomo.domain.model.EngineReadiness =
        engineReadinessRepository.requestEngineStart()

    suspend fun openWorkspace(path: String) {
        switchRootStorageUseCase.updateRootLocation(StorageLocation(path))
    }

    suspend fun rebuildDerivedIndex(): DerivedIndexRebuildSummary = engineReadinessRepository.rebuildDerivedIndex()

    suspend fun createRecoveryDiagnosticReport(): RecoveryDiagnosticReport =
        engineReadinessRepository.createRecoveryDiagnosticReport()

    suspend fun refreshMemos() {
        syncAndRebuildUseCase()
    }
}
