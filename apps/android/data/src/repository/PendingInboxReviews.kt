package com.lomo.data.repository

import com.lomo.data.engine.sha256Hex
import com.lomo.data.sync.pendingreview.FileBackedPendingReviewTable
import com.lomo.data.sync.pendingreview.PendingSyncReviewRecord
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncReviewSession
import com.lomo.domain.model.SyncReviewSessionKind
import com.lomo.domain.repository.WorkspaceSyncGenerationProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import timber.log.Timber

/** Keep only identities on disk. Reconstruct a review from the files that still match it. */
internal class PendingInboxReviews(
    private val table: FileBackedPendingReviewTable,
    private val generationProvider: WorkspaceSyncGenerationProvider,
) {
    private val backend = SyncBackendType.INBOX
    private val kind = SyncReviewSessionKind.SYNC_INBOX_IMPORT_REVIEW

    suspend fun resume(directory: String, files: List<InboxDrop>): SyncReviewSession? {
        val record = table.getByBackend(backend.name, generationProvider.activeGeneration().value) ?: return null
        if (record.reviewKind != kind.name) return null
        val snapshot = try {
            Json.decodeFromString<Capture>(record.payloadJson)
        } catch (error: SerializationException) {
            // behavior-contract: silent-result-ok: an old or damaged preview must be rebuilt before approval.
            Timber.i(error, "Rebuilding inbox preview from its source files")
            return null
        }
        if (snapshot.directory != directory || snapshot.items.isEmpty()) return null
        val current = files.associateBy { it.item.relativePath }
        val items = snapshot.items.map { expected ->
            val drop = current[expected.path] ?: return null
            if (drop.identity() != expected) return null
            drop.item
        }
        return SyncReviewSession(backend, items, record.timestamp, kind)
    }

    suspend fun save(directory: String, drops: List<InboxDrop>, timestamp: Long): SyncReviewSession? {
        val generation = generationProvider.activeGeneration().value
        if (drops.isEmpty()) {
            table.deleteByBackend(backend.name, generation)
            return null
        }
        val capture = Capture(directory, drops.map { it.identity() })
        table.upsert(
            PendingSyncReviewRecord(generation, backend.name, kind.name, timestamp, Json.encodeToString(capture)),
        )
        return SyncReviewSession(backend, drops.map(InboxDrop::item), timestamp, kind)
    }

    private fun InboxDrop.identity() = Source(
        path = item.relativePath,
        source = originalDigest,
        preview = item.incomingContent?.sha256Hex(),
        modified = item.incomingLastModified,
        media = attachments,
        state = item.state.name,
    )

    @Serializable
    private data class Capture(val directory: String, val items: List<Source>)

    @Serializable
    private data class Source(
        val path: String,
        val source: String?,
        val preview: String?,
        val modified: Long?,
        val media: Map<String, String>,
        val state: String,
    )
}
