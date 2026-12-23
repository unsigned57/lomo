package com.lomo.data.sync.pendingreview

import android.content.Context
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Only the inbox review is persisted here. A failed replacement must leave the old decision visible. */
class FileBackedPendingReviewTable(
    private val rootDir: File,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) {
    constructor(context: Context) : this(File(context.filesDir, "lomo-sync-tables"))

    private val file = File(rootDir, "pending_reviews.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val updates = Mutex()

    suspend fun getByBackend(backend: String, workspaceGeneration: String): PendingSyncReviewRecord? =
        withContext(dispatcherProvider.io) {
            records().singleOrNull { it.backend == backend && it.workspaceGeneration == workspaceGeneration }
        }

    suspend fun upsert(record: PendingSyncReviewRecord) = replace(record.backend, record.workspaceGeneration, record)

    suspend fun deleteByBackend(backend: String, workspaceGeneration: String) =
        replace(backend, workspaceGeneration, null)

    suspend fun clearAll() {
        withContext(dispatcherProvider.io) {
            updates.withLock { Files.deleteIfExists(file.toPath()) }
        }
    }

    private fun records(): List<PendingSyncReviewRecord> = try {
        // behavior-contract: blocking-io-ok: readers and writers enter the IO dispatcher before loading records.
        val payload = Files.newBufferedReader(file.toPath()).use { it.readText() }
        json.decodeFromString<ReviewRecords>(payload).items
    } catch (_: NoSuchFileException) {
        // behavior-contract: silent-result-ok: before the first review or after a reset no table exists.
        emptyList()
    } catch (error: SerializationException) {
        // behavior-contract: silent-result-ok: original drops remain available for a fresh review.
        Timber.w(error, "Rebuilding unreadable inbox review metadata")
        emptyList()
    }

    private suspend fun replace(backend: String, generation: String, incoming: PendingSyncReviewRecord?) {
        withContext(dispatcherProvider.io) {
            updates.withLock {
                val prior = records()
                val remaining = prior.filterNot { it.backend == backend && it.workspaceGeneration == generation }
                if (incoming == null && prior.size == remaining.size) return@withLock
                val contents = json.encodeToString(ReviewRecords(remaining + listOfNotNull(incoming)))
                Files.createDirectories(rootDir.toPath())
                val staged = Files.createTempFile(rootDir.toPath(), "reviews-", ".tmp")
                try {
                    staged.toFile().outputStream().use {
                        it.write(contents.toByteArray())
                        it.fd.sync()
                    }
                    Files.move(staged, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(staged)
                }
            }
        }
    }

    @Serializable
    private data class ReviewRecords(val items: List<PendingSyncReviewRecord>)
}
