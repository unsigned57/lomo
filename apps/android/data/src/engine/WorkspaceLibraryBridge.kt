package com.lomo.data.engine

import com.lomo.data.engine.lan.LanWorkspaceMirrorNativeBridge
import com.lomo.domain.model.StorageLocation
import com.lomo.nativebridge.ArchiveFolderHost
import com.lomo.nativebridge.StoreRebuildResult
import com.lomo.nativebridge.WorkspaceLayoutMigrationProgressDto
import com.lomo.nativebridge.WorkspacePhysicalLayoutDto

/** Workspace transfer commands forwarded through the active adapter. */
internal interface WorkspaceLibraryBridge : LanWorkspaceMirrorNativeBridge {
    fun exportArchiveFolder(
        folder: ArchiveFolderHost,
        mediaCapabilities: List<String>,
        sealedYears: List<UShort>,
        compressText: Boolean,
    ): ULong

    fun importArchiveFolder(folder: ArchiveFolderHost): StoreRebuildResult
}

internal interface WorkspaceLayoutAccess {
    fun workspacePhysicalLayout(): WorkspacePhysicalLayoutDto

    fun chooseInitialLayout(sharded: Boolean)

    fun workspaceLayoutMigrationProgress(): WorkspaceLayoutMigrationProgressDto?
}

/** Query free space for the root held by the migration lease. */
internal interface WorkspaceLayoutBridge : WorkspaceLayoutAccess {
    fun migrateWorkspaceLayout(availableBytes: (StorageLocation) -> ULong?): ULong
}
