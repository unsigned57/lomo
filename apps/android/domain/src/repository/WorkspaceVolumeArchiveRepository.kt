package com.lomo.domain.repository

import com.lomo.domain.model.SealedBackup
import com.lomo.domain.usecase.MigrationArchiveSummary

interface WorkspaceVolumeArchiveRepository {
    suspend fun backupToFolder(treeUri: String, sealed: SealedBackup?, compressText: Boolean): MigrationArchiveSummary

    suspend fun restoreFromFolder(treeUri: String): MigrationArchiveSummary
}
