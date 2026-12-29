package com.lomo.data.engine

internal const val SAF_HANDLE_BATCH_SIZE = 512

internal sealed interface ChildLookup {
    data class Found(val id: String) : ChildLookup
    data object AbsentFromListing : ChildLookup
    data object Unknown : ChildLookup
}

private const val MAX_RETAINED_BYTES = 8L * 1024 * 1024
private const val MAX_LISTINGS = 128
private const val ENTRY_OVERHEAD_BYTES = 128L
private const val LISTING_OVERHEAD_BYTES = 256L

/** Two-tier (8 MiB L1 LRU + SQLite L2) memo of complete parent-child SAF document handles. */
internal class DocumentListingCache(
    private val handleStore: SafDocumentHandleStore = BindableSafDocumentHandleStore(),
) {
    private data class ListingKey(val treeUri: String, val parentDocId: String)

    private class CachedListing(val names: HashMap<String, String>, var bytes: Long)

    private val listings = LinkedHashMap<ListingKey, CachedListing>(MAX_LISTINGS, 0.75f, true)
    private val seenTrees = LinkedHashSet<String>()
    private var retainedBytes = 0L

    @Synchronized
    fun clear(includePersistent: Boolean = true) {
        listings.clear()
        retainedBytes = 0L
        if (!includePersistent) return
        val trees = seenTrees.toList()
        seenTrees.clear()
        trees.forEach { tree -> handleStore.clearTree(tree) }
    }

    @Synchronized
    fun lookupChild(treeUri: String, parentDocId: String, name: String): ChildLookup {
        val listing = listings[ListingKey(treeUri, parentDocId)]
        if (listing != null) {
            val id = listing.names[name] ?: return ChildLookup.AbsentFromListing
            return ChildLookup.Found(id)
        }
        seenTrees.add(treeUri)
        val saved = handleStore.get(treeUri, parentDocId, name) ?: return ChildLookup.Unknown
        return ChildLookup.Found(saved.documentId)
    }

    /** Records a create in L1 (when cached) and always updates L2 persistent handles. */
    @Synchronized
    fun noteChildAdded(
        treeUri: String,
        parentDocId: String,
        name: String,
        childDocId: String,
        relativePath: String = "",
        sizeBytes: Long = 0L,
        lastModifiedMs: Long = 0L,
    ) {
        seenTrees.add(treeUri)
        handleStore.upsertBatch(
            treeUri,
            parentDocId,
            listOf(
                SafCachedChild(
                    displayName = name,
                    documentId = childDocId,
                    relativePath = relativePath,
                    sizeBytes = sizeBytes,
                    lastModifiedMs = lastModifiedMs,
                ),
            ),
        )
        val key = ListingKey(treeUri, parentDocId)
        val listing = listings[key] ?: return
        val old = listing.names.put(name, childDocId)
        val bytes = entryBytes(name, childDocId) - (old?.let { entryBytes(name, it) } ?: 0L)
        listing.bytes += bytes
        retainedBytes += bytes
        if (listing.bytes > MAX_RETAINED_BYTES) {
            listings.remove(key)?.let { retainedBytes -= it.bytes }
        }
        trim()
    }

    @Synchronized
    fun noteChildRemoved(treeUri: String, parentDocId: String, name: String, removedDocId: String) {
        seenTrees.add(treeUri)
        val listing = listings[ListingKey(treeUri, parentDocId)]
        if (listing != null) {
            listing.names.remove(name)?.let { old ->
                val bytes = entryBytes(name, old)
                listing.bytes -= bytes
                retainedBytes -= bytes
            }
        }
        listings.remove(ListingKey(treeUri, removedDocId))?.let { retainedBytes -= it.bytes }
        handleStore.deleteEntry(treeUri, parentDocId, name)
        handleStore.deleteSubtree(treeUri, removedDocId)
    }

    @Synchronized
    fun invalidateChild(treeUri: String, parentDocId: String, name: String, documentId: String? = null) {
        seenTrees.add(treeUri)
        listings.remove(ListingKey(treeUri, parentDocId))?.let { retainedBytes -= it.bytes }
        if (documentId != null) {
            listings.remove(ListingKey(treeUri, documentId))?.let { retainedBytes -= it.bytes }
        }
        handleStore.deleteEntry(treeUri, parentDocId, name)
        documentId?.let { handleStore.deleteSubtree(treeUri, it) }
    }

    fun beginCompleteListing(treeUri: String, parentDocId: String, targetLabel: String): ListingIngestion =
        ListingIngestion(this, handleStore, treeUri, parentDocId, targetLabel)

    @Synchronized
    internal fun commitCompleteListing(
        treeUri: String,
        parentDocId: String,
        names: HashMap<String, String>?,
        bytes: Long,
    ) {
        seenTrees.add(treeUri)
        val key = ListingKey(treeUri, parentDocId)
        listings.remove(key)?.let { retainedBytes -= it.bytes }
        if (names == null || bytes > MAX_RETAINED_BYTES) return
        listings[key] = CachedListing(names, bytes)
        retainedBytes += bytes
        trim()
    }

    private fun trim() {
        while (retainedBytes > MAX_RETAINED_BYTES || listings.size > MAX_LISTINGS) {
            val firstKey = listings.keys.first()
            listings.remove(firstKey)?.let { retainedBytes -= it.bytes }
        }
    }
}

/** Streams complete directory observations to chunked L2 persistence while keeping L1 <= 8 MiB. */
internal class ListingIngestion(
    private val cache: DocumentListingCache,
    private val handleStore: SafDocumentHandleStore,
    private val treeUri: String,
    private val parentDocId: String,
    private val targetLabel: String,
) {
    private val l2Chunk = ArrayList<SafCachedChild>(SAF_HANDLE_BATCH_SIZE)
    private val l1Names = HashMap<String, String>()
    private var l1Exceeded = false
    private var l1Bytes = LISTING_OVERHEAD_BYTES + 2L * (treeUri.length + parentDocId.length)

    fun record(child: SafCachedChild) {
        l2Chunk.add(child)
        if (l2Chunk.size >= SAF_HANDLE_BATCH_SIZE) {
            flushL2Chunk()
        }
        if (l1Exceeded) return
        if (l1Names.putIfAbsent(child.displayName, child.documentId) != null) {
            throw PlatformActionAccessException(
                category = "conflict",
                code = "metadata_directory_name_conflict",
                diagnostic = "Directory contains multiple documents with the same name: $targetLabel",
            )
        }
        l1Bytes += entryBytes(child.displayName, child.documentId)
        if (l1Bytes > MAX_RETAINED_BYTES) {
            l1Names.clear()
            l1Exceeded = true
        }
    }

    fun finish() {
        flushL2Chunk()
        cache.commitCompleteListing(treeUri, parentDocId, l1Names.takeUnless { l1Exceeded }, l1Bytes)
    }

    private fun flushL2Chunk() {
        if (l2Chunk.isEmpty()) return
        handleStore.upsertBatch(treeUri, parentDocId, l2Chunk.toList())
        l2Chunk.clear()
    }
}

private fun entryBytes(name: String, documentId: String): Long =
    ENTRY_OVERHEAD_BYTES + 2L * (name.length + documentId.length)
