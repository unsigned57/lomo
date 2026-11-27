package com.lomo.data.engine

import java.util.concurrent.ConcurrentHashMap

/** Retains recent, complete name-to-handle observations for path resolution. */
internal class DocumentListingCache {
    private data class ListingKey(val treeUri: String, val parentDocId: String)
    private data class CachedListing(val names: ConcurrentHashMap<String, String>, var bytes: Long)

    private val listings = LinkedHashMap<ListingKey, CachedListing>(16, 0.75f, true)
    private var retainedBytes = 0L

    @Synchronized
    fun clear() {
        listings.clear()
        retainedBytes = 0L
    }

    @Synchronized
    fun snapshot(treeUri: String, parentDocId: String): Map<String, String>? =
        listings[ListingKey(treeUri, parentDocId)]?.names

    /** Records a create in a complete cached listing, including its added memory cost. */
    @Synchronized
    fun noteChildAdded(treeUri: String, parentDocId: String, name: String, childDocId: String) {
        val key = ListingKey(treeUri, parentDocId)
        val listing = listings[key] ?: return
        val old = listing.names.put(name, childDocId)
        val bytes = entryBytes(name, childDocId) - (old?.let { entryBytes(name, it) } ?: 0L)
        listing.bytes += bytes
        retainedBytes += bytes
        if (listing.bytes > MAX_RETAINED_BYTES) {
            remove(key)
        }
        trim()
    }

    /** Records a removal and invalidates the removed document's own listing. */
    @Synchronized
    fun noteChildRemoved(treeUri: String, parentDocId: String, name: String, removedDocId: String) {
        val listing = listings[ListingKey(treeUri, parentDocId)]
        if (listing != null) {
            listing.names.remove(name)?.let { old ->
                val bytes = entryBytes(name, old)
                listing.bytes -= bytes
                retainedBytes -= bytes
            }
        }
        remove(ListingKey(treeUri, removedDocId))
    }

    @Synchronized
    fun noteChildMoved(treeUri: String, source: ListingChild, target: ListingChild) {
        noteChildRemoved(treeUri, source.parentDocId, source.name, source.documentId)
        noteChildAdded(treeUri, target.parentDocId, target.name, target.documentId)
    }

    @Synchronized
    fun rememberCompleteListing(treeUri: String, parentDocId: String, nameToDocumentId: Map<String, String>) {
        val key = ListingKey(treeUri, parentDocId)
        remove(key)
        val bytes = LISTING_OVERHEAD_BYTES + stringBytes(treeUri) + stringBytes(parentDocId) +
            nameToDocumentId.entries.sumOf { (name, id) -> entryBytes(name, id) }
        // Large complete observations still serve the invoking operation. A later cache miss
        // re-observes the provider and cannot stand in for an authoritative absence.
        if (bytes > MAX_RETAINED_BYTES) return
        listings[key] = CachedListing(ConcurrentHashMap(nameToDocumentId), bytes)
        retainedBytes += bytes
        trim()
    }

    private fun trim() {
        while (retainedBytes > MAX_RETAINED_BYTES || listings.size > MAX_LISTINGS) {
            remove(listings.keys.first())
        }
    }

    private fun remove(key: ListingKey) {
        listings.remove(key)?.let { retainedBytes -= it.bytes }
    }

    private fun entryBytes(name: String, documentId: String): Long =
        ENTRY_OVERHEAD_BYTES + stringBytes(name) + stringBytes(documentId)

    private fun stringBytes(value: String): Long = 2L * value.length

    private companion object {
        const val MAX_RETAINED_BYTES = 8L * 1024 * 1024
        const val MAX_LISTINGS = 128
        const val ENTRY_OVERHEAD_BYTES = 128L
        const val LISTING_OVERHEAD_BYTES = 256L
    }
}

internal data class ListingChild(val parentDocId: String, val name: String, val documentId: String)
