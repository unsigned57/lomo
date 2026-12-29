package com.lomo.app.feature.image

import android.content.Context
import coil3.Extras
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.toUri
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.ImagePreview
import com.lomo.domain.model.ImagePreviewTier
import com.lomo.domain.repository.ImagePreviewRepository
import com.lomo.ui.component.image.imagePreviewTier
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okio.FileSystem

class ImagePreviewFetcherTest : AppFunSpec() {
    init {
        val context = mockk<Context>()
        val imageLoader = mockk<ImageLoader>()

        fun optionsFor(tier: ImagePreviewTier?): Options {
            val extras = if (tier == null) {
                Extras.EMPTY
            } else {
                coil3.request.ImageRequest.Builder(context)
                    .imagePreviewTier(tier)
                    .build()
                    .extras
            }
            return Options(context = context, fileSystem = FileSystem.SYSTEM, extras = extras)
        }

        test("keyer keys local URIs with tier and skips remote or untagged requests") {
            val keyer = ImagePreviewKeyer()
            keyer.key("content://provider/image/1".toUri(), optionsFor(ImagePreviewTier.Grid)) shouldBe
                "lomo-preview|320|content://provider/image/1"
            keyer.key("file:///tmp/photo.jpg".toUri(), optionsFor(ImagePreviewTier.Preview)) shouldBe
                "lomo-preview|1024|file:///tmp/photo.jpg"
            keyer.key("https://example.com/a.jpg".toUri(), optionsFor(ImagePreviewTier.Grid)).shouldBeNull()
            keyer.key("content://provider/image/1".toUri(), optionsFor(null)).shouldBeNull()
        }

        test("fetcher factory handles only tagged local URIs and returns null when preview is unavailable") {
            runTest {
                var response: ImagePreview? = ImagePreview(
                    contentId = "abc",
                    width = 320,
                    height = 240,
                    thumbHash = ByteArray(0),
                    bytes = byteArrayOf(1, 2, 3),
                )
                val repo = lazy<ImagePreviewRepository> {
                    ImagePreviewRepository { _, _ -> response }
                }
                val factory = ImagePreviewFetcher.Factory(repo)

                factory.create("https://example.com/a.jpg".toUri(), optionsFor(ImagePreviewTier.Grid), imageLoader)
                    .shouldBeNull()
                factory.create("file:///tmp/a.jpg".toUri(), optionsFor(null), imageLoader).shouldBeNull()

                val fetcher = factory.create(
                    "file:///tmp/a.jpg".toUri(),
                    optionsFor(ImagePreviewTier.Grid),
                    imageLoader,
                ).shouldNotBeNull()
                val fetched = fetcher.fetch().shouldBeInstanceOf<SourceFetchResult>()
                fetched.dataSource shouldBe DataSource.DISK

                response = null
                fetcher.fetch().shouldBeNull()
            }
        }
    }
}
