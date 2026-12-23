package com.lomo.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk

class ShareCardBitmapRendererImagesTest : AppFunSpec() {
    init {
        test("given remote image paths when resolving decode source then share card skips network image loading") {
            resolveShareCardImageDecodeSource(
                "https://example.invalid/card.png",
            ) shouldBe ShareCardImageDecodeSource.Unsupported
            resolveShareCardImageDecodeSource(
                "HTTP://example.invalid/card.png",
            ) shouldBe ShareCardImageDecodeSource.Unsupported
        }

        test("given only remote image slots when loading share images then no bitmap is loaded") {
            val context = mockk<Context>()

            val loaded =
                loadShareImagesByDestination(
                    context = context,
                    imageDestinations =
                    listOf(
                        "https://example.invalid/card.png",
                        "http://example.invalid/card-2.png",
                    ),
                    resolvedImagePaths =
                    listOf(
                        "https://example.invalid/card.png",
                        "http://example.invalid/card-2.png",
                    ),
                    targetWidth = 320,
                )

            loaded shouldBe emptyMap<String, Bitmap>()
        }

        test("given local image paths when resolving decode source then share card keeps local decode") {
            resolveShareCardImageDecodeSource("content://com.lomo.app/images/1") shouldBe
                ShareCardImageDecodeSource.ContentUri
            resolveShareCardImageDecodeSource("file:///storage/emulated/0/Pictures/card.png") shouldBe
                ShareCardImageDecodeSource.FileUri
            resolveShareCardImageDecodeSource("/storage/emulated/0/Pictures/card.png") shouldBe
                ShareCardImageDecodeSource.FilePath
        }

        test("given image bounds when building decode options then software-renderable ARGB_8888 is requested") {
            val bounds =
                BitmapFactory.Options().apply {
                    outWidth = 2000
                    outHeight = 1000
                }

            val decodeOptions = bounds.toDecodeOptions(targetWidth = 900)

            decodeOptions.inPreferredConfig shouldBe Bitmap.Config.ARGB_8888
            decodeOptions.inSampleSize shouldBe 1
        }
    }
}
