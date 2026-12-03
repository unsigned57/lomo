package com.lomo.data.engine

import com.lomo.data.source.MediaStorageDataSource
import com.lomo.data.source.MediaStorageSelection
import com.lomo.domain.model.ImageLocationIndex
import com.lomo.domain.model.ImageLocationQuery
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.model.StorageLocation
import com.lomo.nativebridge.MediaLocationEntry
import com.lomo.nativebridge.MediaLocationLookup
import com.lomo.nativebridge.SafDocCacheEntry
import com.lomo.nativebridge.SafDocCacheHandle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Metadata row persisted to SQLite (`store.db::saf_doc_cache`). */
internal data class SafCachedChild(
    val displayName: String,
    val documentId: String,
    val relativePath: String = "",
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L,
)

/** L2 persistent SAF document handle store decoupled from Android framework APIs for tests. */
internal interface SafDocumentHandleStore : AutoCloseable {
    fun get(treeUri: String, parentDocId: String, displayName: String): SafCachedChild?

    fun upsertBatch(treeUri: String, parentDocId: String, children: List<SafCachedChild>)

    fun deleteEntry(treeUri: String, parentDocId: String, displayName: String)

    fun deleteSubtree(treeUri: String, documentId: String)

    fun clearTree(treeUri: String)
}

internal class NativeSafDocumentHandleStore(
    private val handle: SafDocCacheHandle,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
) : SafDocumentHandleStore {
    fun beginMediaLocationScan() = handle.beginMediaLocationScan()

    fun appendMediaLocations(scan: String, entries: List<MediaLocationEntry>) =
        handle.appendMediaLocations(scan, entries)

    fun publishMediaLocationScan(scan: String, count: ULong) = handle.publishMediaLocationScan(scan, count)

    fun findMediaLocations(
        scan: String,
        queries: List<ImageLocationQuery>,
    ): Map<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>> {
        val request = queries.map { MediaLocationLookup(path = it.path, basename = it.basename) }
        return handle.lookupMediaLocations(scan, request)
            .groupBy { claim -> queries[claim.requestIndex.toInt()] }
            .mapValues { (_, claims) ->
                claims.associate { claim ->
                    val entry = claim.entry
                    MediaEntryId(
                        entry.relativePath,
                    ) to MediaImageDescriptor(StorageLocation(entry.location), contentId = null)
                }
            }
    }

    override fun get(treeUri: String, parentDocId: String, displayName: String): SafCachedChild? {
        val entry = handle.get(treeUri, parentDocId, displayName) ?: return null
        return SafCachedChild(
            displayName = entry.displayName,
            documentId = entry.documentId,
            relativePath = entry.relativePath,
            sizeBytes = entry.sizeBytes.toLong(),
            lastModifiedMs = entry.lastModifiedMs,
        )
    }

    override fun upsertBatch(treeUri: String, parentDocId: String, children: List<SafCachedChild>) {
        if (children.isEmpty()) return
        val nowMs = currentTimeMillis()
        var offset = 0
        while (offset < children.size) {
            val end = minOf(offset + BATCH_CHUNK_SIZE, children.size)
            val batch =
                children.subList(offset, end).map { child ->
                    SafDocCacheEntry(
                        treeUri = treeUri,
                        parentDocId = parentDocId,
                        displayName = child.displayName,
                        relativePath = child.relativePath,
                        documentId = child.documentId,
                        sizeBytes = child.sizeBytes.coerceAtLeast(0L).toULong(),
                        lastModifiedMs = child.lastModifiedMs,
                        updatedAtMs = nowMs,
                    )
                }
            handle.upsertBatch(batch)
            offset = end
        }
    }

    override fun deleteEntry(treeUri: String, parentDocId: String, displayName: String) {
        handle.deleteEntry(treeUri, parentDocId, displayName)
    }

    override fun deleteSubtree(treeUri: String, documentId: String) {
        handle.deleteSubtree(treeUri, documentId)
    }

    override fun clearTree(treeUri: String) {
        handle.clearTree(treeUri)
    }

    override fun close() {
        handle.close()
    }

    private companion object {
        const val BATCH_CHUNK_SIZE = 512
    }
}

/**
 * Rebindable L2 SAF document handle store held by the singleton [PlatformDocumentsGateway].
 *
 * Pre-mount probes operate while unbound (`get` returns `null`, writes are no-ops). When
 * [BoltFfiNativeEngineFactory] opens a workspace engine, it binds the active projection cache root
 * before session reconcile/rebuild runs, and unbinds on engine retirement or teardown.
 */
internal class BindableSafDocumentHandleStore(
    private val opener: (String) -> SafDocumentHandleStore = { root ->
        NativeSafDocumentHandleStore(SafDocCacheHandle.open(root))
    },
) : SafDocumentHandleStore {
    private val lock = Any()
    private val scanLock = Mutex()
    private var delegate: SafDocumentHandleStore? = null
    private var boundProjectionRoot: String? = null
    private var nextToken = 1L
    private var activeToken = 0L

    suspend fun indexMediaLocations(
        source: MediaStorageDataSource,
        selection: MediaStorageSelection,
    ): ImageLocationIndex = scanLock.withLock {
        val scan = UUID.randomUUID().toString()
        val token = synchronized(lock) {
            requireNativeIndex().beginMediaLocationScan()
            activeToken
        }
        val batch = ArrayList<MediaLocationEntry>(BATCH_SIZE)
        var count = 0uL
        fun flush() {
            if (batch.isEmpty()) return
            synchronized(lock) {
                check(token == activeToken) { "Workspace changed during the media inventory scan" }
                requireNativeIndex().appendMediaLocations(scan, batch)
            }
            count += batch.size.toULong()
            batch.clear()
        }
        source.visitImageFiles(selection) { path, location ->
            batch += MediaLocationEntry(relativePath = path, location = location)
            if (batch.size == BATCH_SIZE) flush()
        }
        flush()
        synchronized(lock) {
            check(token == activeToken) { "Workspace changed during the media inventory scan" }
            requireNativeIndex().publishMediaLocationScan(scan, count)
        }
        object : ImageLocationIndex {
            override fun find(path: String, basename: Boolean): Map<MediaEntryId, MediaImageDescriptor> {
                val query = ImageLocationQuery(path, basename)
                return findBatch(listOf(query))[query].orEmpty()
            }

            override fun findBatch(
                queries: List<ImageLocationQuery>,
            ): Map<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>> = synchronized(lock) {
                if (token == activeToken) {
                    requireNativeIndex().findMediaLocations(scan, queries)
                } else {
                    // A retired workspace cannot grant attachment locations to the new session.
                    emptyMap()
                }
            }
        }
    }

    private fun requireNativeIndex(): NativeSafDocumentHandleStore =
        checkNotNull(delegate as? NativeSafDocumentHandleStore) { "Workspace media index is not bound" }

    fun bindProjectionRoot(projectionRoot: String): Long {
        synchronized(lock) {
            val token = nextToken++
            activeToken = token
            if (boundProjectionRoot == projectionRoot && delegate != null) return token
            clearDelegateLocked()
            delegate = opener(projectionRoot)
            boundProjectionRoot = projectionRoot
            return token
        }
    }

    fun unbind(token: Long) {
        synchronized(lock) {
            if (activeToken != token) return
            activeToken = 0L
            clearDelegateLocked()
        }
    }

    private fun clearDelegateLocked() {
        val previous = delegate
        delegate = null
        boundProjectionRoot = null
        previous?.close()
    }

    override fun get(treeUri: String, parentDocId: String, displayName: String): SafCachedChild? = synchronized(lock) {
        delegate?.get(treeUri, parentDocId, displayName)
    }

    override fun upsertBatch(treeUri: String, parentDocId: String, children: List<SafCachedChild>) {
        synchronized(lock) {
            delegate?.upsertBatch(treeUri, parentDocId, children)
        }
    }

    override fun deleteEntry(treeUri: String, parentDocId: String, displayName: String) {
        synchronized(lock) {
            delegate?.deleteEntry(treeUri, parentDocId, displayName)
        }
    }

    override fun deleteSubtree(treeUri: String, documentId: String) {
        synchronized(lock) {
            delegate?.deleteSubtree(treeUri, documentId)
        }
    }

    override fun clearTree(treeUri: String) {
        synchronized(lock) {
            delegate?.clearTree(treeUri)
        }
    }

    override fun close() {
        synchronized(lock) {
            activeToken = 0L
            clearDelegateLocked()
        }
    }

    private companion object {
        const val BATCH_SIZE = 512
    }
}
