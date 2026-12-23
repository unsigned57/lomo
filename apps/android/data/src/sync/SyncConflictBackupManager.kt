package com.lomo.data.sync

import android.content.Context
import com.lomo.data.engine.isValidWorkspacePath
import com.lomo.domain.repository.SyncConflictBackupRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val KEPT_BACKUPS = 5
private const val TIMESTAMP_WIDTH = 19
private val committedName = Regex("""\d{8}_\d{6}|backup-\d{$TIMESTAMP_WIDTH}""")

class SyncConflictBackupManager(context: Context, private val dispatchers: DispatcherProvider) :
    SyncConflictBackupRepository {
    private val root = File(context.filesDir, "sync_conflict_backups")
    private val writer = Mutex()

    override suspend fun backupFiles(files: Map<String, String>) {
        if (files.isEmpty()) return
        require(files.keys.all(::isValidWorkspacePath)) { "Invalid relative path in conflict backup" }
        withContext(dispatchers.io) {
            fun removeBackup(directory: File) {
                if (!directory.deleteRecursively()) throw IOException("Cannot remove stale conflict backup")
            }

            writer.withLock {
                Files.createDirectories(root.toPath())
                val previous = root.listFiles { file -> file.isDirectory && committedName.matches(file.name) }
                    ?.sortedByDescending { it.name }
                    ?: throw IOException("Cannot list conflict backups")
                val pending = root.resolve(".pending")
                if (pending.exists()) removeBackup(pending)
                Files.createDirectory(pending.toPath())
                try {
                    for ((path, text) in files) {
                        val target = pending.toPath().resolve(path)
                        Files.createDirectories(requireNotNull(target.parent))
                        Files.write(target, text.encodeToByteArray())
                    }
                    Files.move(
                        pending.toPath(),
                        nextDirectory(previous.firstOrNull()).toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } finally {
                    if (pending.exists()) removeBackup(pending)
                }
                previous.drop(KEPT_BACKUPS - 1).forEach(::removeBackup)
            }
        }
    }

    /** Numeric names sort after the legacy date names, even when the clock repeats. */
    private fun nextDirectory(previous: File?): File {
        val now = System.currentTimeMillis()
        val stamp = if (previous != null && previous.name.startsWith("backup-")) {
            maxOf(now, Math.addExact(previous.name.removePrefix("backup-").toLong(), 1L))
        } else {
            now
        }
        return root.resolve("backup-" + stamp.toString().padStart(TIMESTAMP_WIDTH, '0'))
    }
}
