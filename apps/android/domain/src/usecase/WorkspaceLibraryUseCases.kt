package com.lomo.domain.usecase

import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.GitMediaConflictChoice
import com.lomo.domain.model.GitMediaConflictPage
import com.lomo.domain.model.GitMediaSyncProvider
import com.lomo.domain.model.SealedBackup
import com.lomo.domain.repository.GitMediaSyncConfiguration
import com.lomo.domain.repository.WorkspaceLayoutRepository
import com.lomo.domain.repository.WorkspaceMirrorService
import com.lomo.domain.repository.WorkspaceVolumeArchiveRepository

class WorkspaceArchiveUseCase(private val archives: WorkspaceVolumeArchiveRepository) {
    suspend fun backup(treeUri: String, sealed: SealedBackup?, compressText: Boolean) =
        archives.backupToFolder(treeUri, sealed, compressText)

    suspend fun restore(treeUri: String) = archives.restoreFromFolder(treeUri)
}

class WorkspaceLayoutUseCase(private val layout: WorkspaceLayoutRepository) {
    suspend fun inspect() = layout.inspect()

    suspend fun migrate() = layout.migrate()
}

class GitMediaSyncUseCase(private val configuration: GitMediaSyncConfiguration) {
    val provider = configuration.provider
    val status = configuration.status

    suspend fun selectProvider(provider: GitMediaSyncProvider) = configuration.selectProvider(provider)

    suspend fun conflicts(cursor: UInt) = configuration.conflicts(cursor)

    suspend fun resolve(page: GitMediaConflictPage, path: String, choice: GitMediaConflictChoice) =
        configuration.resolve(page, path, choice)
}

class WorkspaceMirrorUseCase(private val mirror: WorkspaceMirrorService) {
    val status = mirror.workspaceMirrorStatus

    fun pair(device: DiscoveredDevice) = mirror.pairWorkspacePeer(device)

    fun receive(device: DiscoveredDevice) = mirror.receiveWorkspaceFrom(device)

    fun send(device: DiscoveredDevice) = mirror.sendWorkspaceTo(device)

    fun cancelReceive() = mirror.cancelWorkspaceReceive()
}
