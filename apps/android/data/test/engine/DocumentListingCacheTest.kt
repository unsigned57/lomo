package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import io.kotest.matchers.shouldBe

class DocumentListingCacheTest : DataFunSpec() {
    init {
        test("large directory hints evict older listings within the byte budget") {
            val cache = DocumentListingCache()
            val files = (1..2_200).associate { index ->
                "$index.jpg" to "${"id/".repeat(330)}/$index"
            }
            cache.rememberCompleteListing("tree", "old", files)
            cache.rememberCompleteListing("tree", "recent", files)

            cache.snapshot("tree", "old") shouldBe null
            cache.snapshot("tree", "recent")?.get("1.jpg") shouldBe files["1.jpg"]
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
