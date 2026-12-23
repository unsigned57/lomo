package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.workspaceTest
import com.lomo.nativebridge.SafDocCacheHandle
import io.kotest.matchers.shouldBe

class DocumentListingCacheTest : DataFunSpec() {
    init {
        test("before a database is mounted, the retained working set is bounded by 128 directories") {
            val cache = DocumentListingCache()
            val folders = (1..180).map { "folder-$it" }
            for (folder in folders) {
                cache.observe(folder, listOf(SafCachedChild("photo.jpg", "id-$folder")))
            }

            val available = folders.count { cache.lookupChild(TREE, it, "photo.jpg") is ChildLookup.Found }
            (available in 1..128) shouldBe true
            cache.lookupChild(TREE, folders.last(), "photo.jpg") shouldBe ChildLookup.Found("id-${folders.last()}")
        }

        test(
            "two listings of over four MiB each cannot both stay resident and a mounted cache can still recover them",
        ) {
            val rows = (1..2_200).map { SafCachedChild("$it.jpg", "id/".repeat(330) + it) }
            val folders = listOf("first", "second")
            val unbound = DocumentListingCache()
            folders.forEach { unbound.observe(it, rows) }
            val retained = folders.count { unbound.lookupChild(TREE, it, "1.jpg") is ChildLookup.Found }
            (retained <= 1) shouldBe true
            workspaceTest { root ->
                NativeSafDocumentHandleStore(SafDocCacheHandle.open(root.absolutePath)).use { store ->
                    val cache = DocumentListingCache(store)
                    folders.forEach { cache.observe(it, rows) }
                    val first = rows.first()
                    for (folder in folders) {
                        cache.lookupChild(TREE, folder, first.displayName) shouldBe ChildLookup.Found(first.documentId)
                    }
                    cache.invalidateChild(TREE, "first", first.displayName, first.documentId)
                    cache.lookupChild(TREE, "first", first.displayName) shouldBe ChildLookup.Unknown
                    cache.clear()
                    cache.lookupChild(TREE, "second", first.displayName) shouldBe ChildLookup.Unknown
                }
            }
        }
    }
}

private fun DocumentListingCache.observe(folder: String, files: List<SafCachedChild>) {
    val listing = beginCompleteListing(TREE, folder, folder)
    files.forEach(listing::record)
    listing.finish()
}

private const val TREE = "content://provider/tree/library"
