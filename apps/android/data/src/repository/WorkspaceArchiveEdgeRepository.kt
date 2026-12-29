package com.lomo.data.repository

import android.content.Context
import com.lomo.data.engine.archive.ArchivePort
import com.lomo.data.engine.media.WorkspaceFilesystemRoot
import com.lomo.domain.repository.MigrationArchiveRepository
import com.lomo.domain.repository.SyncPolicyRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.MigrationArchiveSummary
import com.lomo.domain.usecase.MigrationEnvelopeException
import com.lomo.domain.usecase.MigrationSettingsSummary
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/**
 * Production workspace archive edge after P4-10B: path-only [ArchivePort] (Rust archive v2).
 *
 * Encrypted settings/credentials remain Kotlin-owned via [MigrationSettingsStore].
 * Old Kotlin ZIP manifest/dry-run/staging tails are deleted (unsupported archive version at Rust).
 */
class WorkspaceArchiveEdgeRepository
constructor(
    private val context: Context,
    private val archivePort: ArchivePort,
    private val workspaceRoot: WorkspaceFilesystemRoot,
    private val settingsStore: MigrationSettingsStore,
    private val invalidation: StoreInvalidationBus,
    private val syncPolicyRepository: SyncPolicyRepository,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : MigrationArchiveRepository {
    override suspend fun importAllNotesArchive(input: InputStream): MigrationArchiveSummary =
        withContext(dispatcherProvider.io) {
            val root = File(requireDirectWorkspaceRoot()).canonicalFile
            val parent = requireNotNull(root.parentFile) { "Restore needs a parent for the generation switch" }
            // Both renames must stay on the workspace filesystem. Rust exclusively creates
            // the staging leaf, so only reserve a fresh parent here.
            val scratch = Files.createTempDirectory(parent.toPath(), ".lomo-archive-").toFile()
            val staging = File(scratch, "incoming")
            val previous = File(scratch, "incoming.previous")
            val result = try {
                restoreNotes(input, root, staging)
            } catch (failure: Exception) {
                if (previous.exists()) {
                    failure.addSuppressed(IOException("Previous workspace retained at $previous"))
                } else if (!scratch.deleteRecursively()) {
                    failure.addSuppressed(IOException("Failed to clean restore staging at $scratch"))
                }
                throw failure
            }
            if (!scratch.deleteRecursively()) throw IOException("Failed to clean completed restore at $scratch")
            result
        }

    private fun restoreNotes(input: InputStream, root: File, staging: File): MigrationArchiveSummary {
        // behavior-contract: blocking-io-ok: the Direct restore caller owns the IO dispatcher
        val archive = File.createTempFile("lomo-archive-input-", ".zip", context.cacheDir)
        val rebuild = try {
            archive.outputStream().use { destination -> input.copyTo(destination) }
            archivePort.archiveImportRebuild(root.absolutePath, archive.absolutePath, staging.absolutePath)
        } finally {
            if (!archive.delete()) timber.log.Timber.w("Unable to remove the temporary archive input")
        }
        invalidation.reanchorProjection(rebuild.highWaterRevision)
        return MigrationArchiveSummary(
            noteCount = rebuild.memosIndexed.toInt().coerceAtLeast(0),
            trashCount = 0,
            imageCount = rebuild.attachmentCount.toInt().coerceAtLeast(0),
            voiceCount = 0,
        )
    }

    override suspend fun exportEncryptedSettings(output: OutputStream, password: String): MigrationSettingsSummary =
        withContext(dispatcherProvider.io) {
            require(password.isNotBlank()) { "Migration password must not be blank" }
            val snapshot = settingsStore.snapshot()
            val plainText = migrationJson.encodeToString(snapshot).toByteArray(Charsets.UTF_8)
            output.write(
                encryptSettings(plainText = plainText, password = password).toByteArray(Charsets.UTF_8),
            )
            snapshot.toSummary()
        }

    override suspend fun importEncryptedSettings(input: InputStream, password: String): MigrationSettingsSummary =
        withContext(dispatcherProvider.io) {
            require(password.isNotBlank()) { "Migration password must not be blank" }
            // Untrusted input is byte-budgeted before it is materialized.
            val envelopeText = input.readSettingsEnvelopeText()
            val plainText = decryptSettings(envelopeText = envelopeText, password = password)
            val snapshot =
                try {
                    migrationJson.decodeFromString<MigrationSettingsSnapshot>(
                        plainText.toString(Charsets.UTF_8),
                    )
                } catch (exception: SerializationException) {
                    throw MigrationEnvelopeException("Migration settings file is not valid", exception)
                } catch (exception: IllegalArgumentException) {
                    throw MigrationEnvelopeException("Migration settings file is not valid", exception)
                }
            (settingsStore as? MigrationSettingsRestoreValidator)?.validateRestore(snapshot)
            settingsStore.restore(snapshot)
            // A restored backend selection bypasses setRemoteSyncBackend, so reconcile the
            // persisted choice with the work schedule before reporting success.
            syncPolicyRepository.applyRemoteSyncPolicy()
            snapshot.toSummary()
        }

    private fun requireDirectWorkspaceRoot(): String = workspaceRoot.absolutePathOrNull()
        ?: error("Archive path FFI requires an active Direct workspace root")
}
