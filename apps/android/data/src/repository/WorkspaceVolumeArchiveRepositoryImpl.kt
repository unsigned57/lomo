package com.lomo.data.repository

import android.content.ContentResolver
import android.content.Context
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.lomo.data.engine.CapabilityRegistry
import com.lomo.data.engine.ManagedEngineSession
import com.lomo.data.engine.RootCapabilityGrant
import com.lomo.data.source.StorageRootType
import com.lomo.data.source.WorkspaceConfigSource
import com.lomo.domain.model.SealedBackup
import com.lomo.domain.repository.WorkspaceVolumeArchiveRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.MigrationArchiveSummary
import com.lomo.nativebridge.ArchiveFolderHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

internal class WorkspaceVolumeArchiveRepositoryImpl(
    private val context: Context,
    private val engine: ManagedEngineSession,
    private val capabilities: CapabilityRegistry,
    private val roots: WorkspaceConfigSource,
    private val dispatchers: DispatcherProvider,
) : WorkspaceVolumeArchiveRepository {
    override suspend fun backupToFolder(
        treeUri: String,
        sealed: SealedBackup?,
        compressText: Boolean,
    ): MigrationArchiveSummary = withContext(
        dispatchers.io,
    ) {
        val parent = selectedFolder(treeUri)
        val previous = sealed?.let { selectedFolder(it.treeUri) }
        val directory = parent.createDirectory("Lomo-${UUID.randomUUID()}")
            ?: throw IOException("Unable to create a backup folder")
        val grants = mutableListOf<RootCapabilityGrant>()
        try {
            val mediaRoots = listOfNotNull(
                roots.getRootFlow(StorageRootType.IMAGE).first(),
                roots.getRootFlow(StorageRootType.VOICE).first(),
            )
            for (root in mediaRoots.distinct()) {
                grants += if (root.startsWith("content:")) {
                    capabilities.register(treeUri = root)
                } else {
                    capabilities.registerDirect(rootPath = File(root))
                }
            }
            val files = engine.exportArchiveFolder(
                BackupFolderHost(context.contentResolver, directory, readFolder = previous ?: directory),
                grants.map { it.capabilityToken },
                sealed?.years.orEmpty(),
                compressText,
            )
            MigrationArchiveSummary(fileCount = files.toLong())
        } catch (failure: Exception) {
            if (!directory.delete()) {
                failure.addSuppressed(IOException("Unable to remove the incomplete backup folder"))
            }
            throw failure
        } finally {
            grants.forEach { capabilities.revoke(it.capabilityToken) }
        }
    }

    override suspend fun restoreFromFolder(treeUri: String): MigrationArchiveSummary = withContext(dispatchers.io) {
        val rebuilt = BackupFolderHost(context.contentResolver, selectedFolder(treeUri)).use { folder ->
            engine.importArchiveFolder(folder)
        }
        MigrationArchiveSummary(fileCount = rebuilt.fileCount.toLong())
    }

    private fun selectedFolder(treeUri: String): DocumentFile =
        DocumentFile.fromTreeUri(context, treeUri.toUri())?.takeIf { it.isDirectory }
            ?: throw IOException("The selected backup folder is unavailable")
}

private class BackupFolderHost(
    private val resolver: ContentResolver,
    private val folder: DocumentFile,
    private val readFolder: DocumentFile = folder,
) : ArchiveFolderHost,
    AutoCloseable {
    private val inputs = mutableMapOf<ULong, InputStream>()
    private var nextInput = 0uL
    override fun publish(name: String, artifact: String) {
        val source = File(artifact)
        val output = createOutput(name)
        output.use { destination ->
            val bytes = source.inputStream().use { it.copyTo(destination) }
            if (bytes != source.length()) throw IOException("Incomplete backup write for $name")
        }
    }

    private fun createOutput(name: String): java.io.OutputStream {
        val type = when {
            name.endsWith(".tar") -> "application/x-tar"
            name.endsWith(".tar.zst") -> "application/zstd"
            else -> "application/octet-stream"
        }
        val document = folder.createFile(type, name)?.takeIf { it.name == name }
            ?: throw IOException("Unable to create backup file $name")
        return resolver.openOutputStream(document.uri) ?: throw IOException("Unable to open $name")
    }

    override fun fetch(name: String, artifact: String, maxBytes: ULong) {
        inputStream(name).use { input ->
            File(artifact).outputStream().use { output ->
                val buffer = ByteArray(ARCHIVE_BLOCK_BYTES)
                var bytes = 0uL
                while (true) {
                    // behavior-contract: loop-io-ok: bounded buffer for one verified-volume staging stream
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += count.toULong()
                    if (bytes > maxBytes) throw IOException("Backup file $name exceeds its declared limit")
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    override fun openInput(name: String): ULong {
        check(inputs.size < ARCHIVE_INPUT_STREAMS) { "Too many active archive input streams" }
        val handle = ++nextInput
        inputs[handle] = inputStream(name)
        return handle
    }

    override fun readInput(inputId: ULong, maxBytes: UInt): ByteArray {
        require(maxBytes in 1u..ARCHIVE_BLOCK_BYTES.toUInt()) { "Archive input block is outside the supported range" }
        val input = checkNotNull(inputs[inputId]) { "Unknown archive input handle" }
        val buffer = ByteArray(maxBytes.toInt())
        val read = input.read(buffer)
        if (read < 0) {
            inputs.remove(inputId)
            input.close()
            return ByteArray(0)
        }
        if (read == 0) throw IOException("Backup provider returned an empty block before EOF")
        return if (read == buffer.size) buffer else buffer.copyOf(read)
    }

    override fun close() {
        val open = inputs.values.toList()
        inputs.clear()
        var failure: IOException? = null
        for (input in open) {
            try {
                input.close()
            } catch (error: IOException) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    private fun inputStream(name: String): InputStream {
        val document = readFolder.findFile(name)?.takeIf { it.isFile } ?: throw IOException("Missing backup file $name")
        return resolver.openInputStream(document.uri) ?: throw IOException("Unable to open $name")
    }
}

private const val ARCHIVE_BLOCK_BYTES = 64 * 1024
private const val ARCHIVE_INPUT_STREAMS = 2
