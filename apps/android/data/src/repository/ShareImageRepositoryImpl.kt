package com.lomo.data.repository

import android.content.Context
import com.lomo.domain.repository.ShareImageRepository
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

class ShareImageRepositoryImpl(
    private val context: Context,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : ShareImageRepository {
    override suspend fun storeShareImage(fileNamePrefix: String, writer: suspend (OutputStream) -> Unit): String =
        withContext(dispatcherProvider.io) {
            val directory = File(context.cacheDir, "shared_memos")
            Files.createDirectories(directory.toPath())
            val output = File(directory, "${fileNamePrefix}_${UUID.randomUUID()}.png")
            val temp = File(directory, "${output.name}.tmp")
            try {
                temp.outputStream().use { writer(it) }
                currentCoroutineContext().ensureActive()
                try {
                    Files.move(temp.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), output.toPath())
                }
            } finally {
                discard(temp)
            }
            prune(directory, output)
            output.absolutePath
        }

    private fun prune(directory: File, newest: File) {
        val files = directory.listFiles()
        if (files == null) {
            Timber.w("Share cache could not be enumerated")
            return
        }
        val threshold = System.currentTimeMillis() - MAX_AGE_MS
        // The cap covers published images. Other encoders may still be writing their temporary files.
        files.asSequence()
            .filter { it != newest && it.isFile }
            .filter { file ->
                val stale = file.lastModified() < threshold
                if (stale) discard(file)
                !stale && file.extension == "png"
            }.sortedByDescending(File::lastModified)
            .drop(MAX_FILES - 1)
            .forEach(::discard)
    }

    private fun discard(file: File) {
        try {
            Files.deleteIfExists(file.toPath())
        } catch (error: IOException) {
            Timber.w(error, "Share cache cleanup deferred")
        }
    }

    private companion object {
        const val MAX_FILES = 40
        const val MAX_AGE_MS = 48L * 60 * 60 * 1000
    }
}
