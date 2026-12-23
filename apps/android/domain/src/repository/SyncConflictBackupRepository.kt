package com.lomo.domain.repository

/** Preserve local conflict text under its original relative path before applying a decision. */
fun interface SyncConflictBackupRepository {
    suspend fun backupFiles(files: Map<String, String>)
}
