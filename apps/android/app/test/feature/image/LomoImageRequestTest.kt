package com.lomo.app.feature.image

import android.content.Context
import coil3.size.Dimension
import coil3.size.Scale
import coil3.size.Size
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.ui.component.image.imagePreviewTier
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest

class LomoImageRequestTest : AppFunSpec() {
    init {
        test("sized image request lets Coil compute the request cache key") {
            val url = "file:///lomo/sample.jpg"
            val context = mockk<Context>(relaxed = true)

            val request = lomoSizedImageRequest(context = context, url = url)

            request.memoryCacheKey shouldBe null
            request.placeholderMemoryCacheKey shouldBe null
            request.data shouldBe url
        }

        test("gallery background requests the same grid tier even when a derivative is unavailable") {
            runTest {
                val context = mockk<Context>(relaxed = true)
                val url = "content://images/photo"

                val request = galleryBackgroundImageRequest(context, url)

                request.data shouldBe url
                request.imagePreviewTier shouldBe ImagePreviewTier.Grid
                request.memoryCacheKey shouldBe null
                request.placeholderMemoryCacheKey shouldBe null
                request.sizeResolver.size() shouldBe Size(Dimension.Pixels(320), Dimension.Pixels(320))
                request.scale shouldBe Scale.FIT
            }
        }

        test("createImagePreloadRequest preserves the rendered feed size") {
            runTest {
                val url = "file:///lomo/feed-sample.jpg"
                val context = mockk<Context>(relaxed = true)
                val preloadSpec =
                    ImagePreloadSpec(
                        url = url,
                        size = FeedImagePreloadSize(widthPx = 720, heightPx = 405),
                    )

                val request = createImagePreloadRequest(context = context, spec = preloadSpec)

                request.memoryCacheKey shouldBe null
                request.placeholderMemoryCacheKey shouldBe null
                request.data shouldBe url
                request.sizeResolver.size() shouldBe
                    Size(
                        width = Dimension.Pixels(720),
                        height = Dimension.Pixels(405),
                    )
            }
        }
    }
}
