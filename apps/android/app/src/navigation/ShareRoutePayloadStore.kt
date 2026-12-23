package com.lomo.app.navigation

import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.FileTime
import java.util.Base64

/** A share carries only an opaque key. Consuming it removes its durable copy before returning the text. */
class ShareRoutePayloadStore(
    private val directory: File,
    private val io: CoroutineDispatcher = DispatcherProvider.Default.io,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val writes = Mutex()
    private val memoryOnly = NavigationPayloadRegistry<String>(clock)

    suspend fun putMemoContent(content: String): String = withContext(io) {
        writes.withLock {
            try {
                Files.createDirectories(directory.toPath())
                val now = clock()
                val temp = Files.createTempFile(directory.toPath(), "share-", ".tmp")
                try {
                    temp.toFile().writeText(content)
                    Files.setLastModifiedTime(temp, FileTime.fromMillis(now))
                    prune(now)
                    val key = newRouteKey()
                    Files.move(temp, file(key).toPath(), ATOMIC_MOVE)
                    key
                } finally {
                    Files.deleteIfExists(temp)
                }
            } catch (error: IOException) {
                Timber.w(error, "Share remains available in this process only")
                memoryOnly.put(content)
            } catch (error: SecurityException) {
                Timber.w(error, "Share cache directory unavailable")
                memoryOnly.put(content)
            }
        }
    }

    suspend fun consumeMemoContent(key: String): String? = withContext(io) {
        if (key.isBlank()) return@withContext null
        memoryOnly.remove(key)?.let { return@withContext it }
        val target = file(key)
        try {
            if (!target.isFile) return@withContext null
            val expired = clock() - target.lastModified() > ROUTE_TTL_MILLIS
            val text = if (expired) null else target.readText()
            // Only the consumer that successfully removes the file may deliver its contents.
            Files.delete(target.toPath())
            text
        } catch (error: IOException) {
            // behavior-contract: silent-result-ok: unconfirmed removal must show the unavailable-share state.
            Timber.w(error, "Cannot consume the share exactly once")
            null
        } catch (error: SecurityException) {
            // behavior-contract: silent-result-ok: the owner must reopen the memo to share it again.
            Timber.w(error, "Cannot access the selected share")
            null
        }
    }

    private fun prune(now: Long) {
        val files = directory.listFiles { file -> file.isFile && file.extension == "payload" }
            ?: throw IOException("Cannot enumerate the share cache")
        files.sortedByDescending(File::lastModified).forEachIndexed { index, file ->
            if (index >= ROUTE_CAPACITY - 1 || now - file.lastModified() > ROUTE_TTL_MILLIS) {
                Files.deleteIfExists(file.toPath())
            }
        }
    }

    private fun file(key: String): File {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray())
        return File(directory, "$encoded.payload")
    }
}
