package com.lomo.domain.repository

import com.lomo.domain.model.MediaDirectoryChange
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceRootTransition
import kotlinx.coroutines.flow.Flow

interface DirectorySettingsRepository {
    fun observeLocation(area: StorageArea): Flow<StorageLocation?>

    suspend fun currentLocation(area: StorageArea): StorageLocation?

    suspend fun applyLocation(update: StorageAreaUpdate)
    fun observeDisplayName(area: StorageArea): Flow<String?>
    suspend fun currentRootLocation(): StorageLocation? = currentLocation(StorageArea.ROOT)

    suspend fun prepareRootTransition(
        candidate: StorageLocation,
        mediaChange: MediaDirectoryChange?,
    ): WorkspaceRootTransition

    suspend fun markRootTransitionActivated(transitionId: String): WorkspaceRootTransition

    suspend fun commitRootTransition(transitionId: String)

    suspend fun rollbackRootTransition(transitionId: String)

    suspend fun pendingRootTransition(): WorkspaceRootTransition?

    suspend fun recoverRootLocation(): StorageLocation?
}
