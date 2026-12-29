package com.lomo.data.repository

import android.content.Context
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.source.directoryDisplayName
import com.lomo.data.source.releaseOrphanedTreePermissions
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceRootTransition
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class DirectorySettingsRepositoryImpl(
    private val context: Context,
    private val dataStore: LomoDataStore,
    private val dispatchers: DispatcherProvider,
) : DirectorySettingsRepository {
    override fun observeLocation(area: StorageArea): Flow<StorageLocation?> = dataStore.observeLocation(area)

    override suspend fun currentLocation(area: StorageArea): StorageLocation? = observeLocation(area).first()

    override fun observeDisplayName(area: StorageArea): Flow<String?> =
        observeLocation(area).map { context.directoryDisplayName(it?.raw, dispatchers) }

    override suspend fun applyLocation(update: StorageAreaUpdate) = withContext(dispatchers.io) {
        update.location?.let { candidate ->
            context.releaseOrphanedTreePermissions(dataStore.activeDirectoryLocations() + candidate.raw)
        }
        dataStore.updateLocation(update)
    }

    override suspend fun prepareRootTransition(
        candidate: StorageLocation,
        mediaChange: com.lomo.domain.model.MediaDirectoryChange?,
    ): WorkspaceRootTransition = dataStore.prepareRootTransition(currentRootLocation(), candidate, mediaChange)

    override suspend fun markRootTransitionActivated(transitionId: String): WorkspaceRootTransition =
        dataStore.markRootTransitionActivated(transitionId)

    override suspend fun commitRootTransition(transitionId: String) {
        dataStore.commitRootTransition(transitionId)
    }

    override suspend fun rollbackRootTransition(transitionId: String) {
        dataStore.rollbackRootTransition(transitionId)
    }

    override suspend fun pendingRootTransition(): WorkspaceRootTransition? = dataStore.pendingRootTransition()

    override suspend fun recoverRootLocation(): StorageLocation? = dataStore.recoverRootLocation()
}
