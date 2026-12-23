package com.lomo.app.feature.image

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.imageMemoFixture
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe

class ImageViewerRequestTest : AppFunSpec() {
    init {
        test("given a memo image when opened then clicked index and metadata travel together") {
            val memo = imageMemoFixture(listOf("a.jpg", "b.jpg", "c.jpg"))
            val request = createImageViewerRequest(memo, "b.jpg")
            request.imageUrls shouldBe listOf("a.jpg", "b.jpg", "c.jpg")
            request.initialIndex shouldBe 1
            request.memo shouldBe memo
        }
        test("given an image absent from the memo when opened then the invalid request rejects") {
            shouldThrow<IllegalArgumentException> { createImageViewerRequest(imageMemoFixture(), "missing.jpg") }
        }
    }
}
