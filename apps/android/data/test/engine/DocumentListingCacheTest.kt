package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import io.kotest.matchers.shouldBe

class DocumentListingCacheTest : DataFunSpec() {
    init {
        test("large directory hints evict older L1 listings while persisting into L2 handleStore") {
            val l2 = InMemorySafDocumentHandleStore()
            val cache = DocumentListingCache(handleStore = l2)
            val files = (1..2_200).associate { index ->
                "$index.jpg" to "${"id/".repeat(330)}/$index"
            }
            cache.rememberCompleteListing("tree", "old", files)
            cache.rememberCompleteListing("tree", "recent", files)

            cache.snapshot("tree", "old") shouldBe null
            cache.snapshot("tree", "recent")?.get("1.jpg") shouldBe files["1.jpg"]
            // Even after L1 eviction, L2 serves the handle.
            cache.lookupChild("tree", "old", "1.jpg") shouldBe files["1.jpg"]

            // Stale child invalidation removes from L2 and clears L1 parent.
            cache.invalidateChild("tree", "recent", "1.jpg", files["1.jpg"])
            cache.snapshot("tree", "recent") shouldBe null
            cache.lookupChild("tree", "recent", "1.jpg") shouldBe null

            cache.clear()
            l2.get("tree", "old", "1.jpg") shouldBe null
        }

        test("many small directories evict the least recently used hint") {
            val cache = DocumentListingCache()
            repeat(128) { index ->
                cache.rememberCompleteListing("tree", "$index", mapOf("photo.jpg" to "photo-$index"))
            }
            cache.snapshot("tree", "0")?.get("photo.jpg") shouldBe "photo-0"

            cache.rememberCompleteListing("tree", "new", mapOf("photo.jpg" to "photo-new"))

            cache.snapshot("tree", "1") shouldBe null
            cache.snapshot("tree", "0")?.get("photo.jpg") shouldBe "photo-0"
            cache.snapshot("tree", "new")?.get("photo.jpg") shouldBe "photo-new"
        }
    }
}

internal class InMemorySafDocumentHandleStore : SafDocumentHandleStore {
    private val map = linkedMapOf<Triple<String, String, String>, SafCachedChild>()

    @Synchronized
    override fun get(treeUri: String, parentDocId: String, displayName: String): SafCachedChild? =
        map[Triple(treeUri, parentDocId, displayName)]

    @Synchronized
    override fun upsertBatch(treeUri: String, parentDocId: String, children: List<SafCachedChild>) {
        for (child in children) {
            map[Triple(treeUri, parentDocId, child.displayName)] = child
        }
    }

    @Synchronized
    override fun deleteEntry(treeUri: String, parentDocId: String, displayName: String) {
        map.remove(Triple(treeUri, parentDocId, displayName))
    }

    @Synchronized
    override fun deleteSubtree(treeUri: String, documentId: String) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val (key, value) = it.next()
            if (key.first == treeUri && (key.second == documentId || value.documentId == documentId)) {
                it.remove()
            }
        }
    }

    @Synchronized
    override fun clearTree(treeUri: String) {
        val it = map.keys.iterator()
        while (it.hasNext()) {
            if (it.next().first == treeUri) it.remove()
        }
    }

    override fun close() = Unit
}
