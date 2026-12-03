package com.lomo.data.engine

import com.lomo.data.engine.lan.LanWorkspaceMirrorNativeBridge
import com.lomo.domain.model.StorageLocation
import com.lomo.nativebridge.ArchiveFolderHost
import com.lomo.nativebridge.StoreRebuildResult
import com.lomo.nativebridge.WorkspacePhysicalLayoutDto

/** Workspace transfer and layout commands forwarded through the active native adapter. */
internal interface WorkspaceLibraryBridge : LanWorkspaceMirrorNativeBridge {
    fun exportArchiveFolder(
        folder: ArchiveFolderHost,
        mediaCapabilities: List<String>,
        sealedYears: List<UShort>,
        compressText: Boolean,
    ): ULong

    fun importArchiveFolder(folder: ArchiveFolderHost): StoreRebuildResult

    fun workspacePhysicalLayout(): WorkspacePhysicalLayoutDto
}

internal interface WorkspaceLayoutMigrationBridge {
    fun migrateWorkspaceLayout(availableBytes: (StorageLocation) -> ULong?): ULong
}
