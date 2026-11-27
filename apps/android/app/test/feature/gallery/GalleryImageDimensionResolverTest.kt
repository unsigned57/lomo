package com.lomo.app.feature.gallery

import android.media.ExifInterface
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest

/*
 * Behavior Contract:
 * - Unit under test: GalleryImageDimensionResolver.
 * - Owning layer: app
 * - Capability: resolved image aspects stay available when the gallery screen is recreated, respect EXIF orientation, and stay bounded via incremental LRU updates.
 *
 * Scenarios:
 * - Given an aspect resolved by an earlier resolver, when a new resolver instance resolves the
 *   same image, then it starts with the previously resolved aspect.
 * - Given raw width/height and EXIF orientation tags, when computing aspect ratio, then 90/270/transpose/transverse orientations swap dimensions while normal/180/flip orientations preserve width/height.
 * - Given a bounded maxEntries capacity, when resolving more distinct images than maxEntries, then aspectFlow retains only the newest maxEntries items and evicts the oldest entries.
 *
 * Observable outcomes: a new resolver instance starts with an aspect resolved by an earlier resolver, orientation-corrected aspect ratios, and bounded LRU eviction in aspectFlow.
 *
 * TDD proof:
 * - Fails before the fix because the resolver cache is instance-local, so returning from reel
 *   exposes an empty aspect map.
 *
 * Excludes: BitmapFactory decoding details, ContentResolver I/O, Compose rendering, navigation wiring.
 * Test Change Justification:
 * - Reason category: behavior contract clarified for shared aspect cache.
 * - Old behavior/assertion being replaced: instance-local aspect resolution assumption.
 * - Why old assertion is no longer correct: the aspect cache is shared so recreation keeps resolved aspects.
 * - Coverage preserved by: the cross-instance aspect resolution case.
 * - Why this is not fitting the test to the implementation: the shared-cache behavior is the intended product contract.
 */
class GalleryImageDimensionResolverTest : AppFunSpec() {
    init {
        test("new resolver instance starts with previously resolved aspect") {
            runTest {
                val imageUrl = "https://example.com/gallery-cache-proof.jpg"
                val firstResolver = GalleryImageDimensionResolver(mockk())

                (firstResolver.resolve(imageUrl)) shouldBe (GALLERY_DEFAULT_ASPECT_RATIO)

                val recreatedResolver = GalleryImageDimensionResolver(mockk())

                (recreatedResolver.aspectFlow.value[imageUrl]) shouldBe (GALLERY_DEFAULT_ASPECT_RATIO)
            }
        }

        test("aspectRatioWithExifOrientation swaps dimensions for rotated orientations") {
            val expectedLandscape = 4f / 3f
            val expectedPortrait = 3f / 4f

            aspectRatioWithExifOrientation(4000, 3000, ExifInterface.ORIENTATION_UNDEFINED) shouldBe expectedLandscape
            aspectRatioWithExifOrientation(4000, 3000, ExifInterface.ORIENTATION_NORMAL) shouldBe expectedLandscape
            aspectRatioWithExifOrientation(
                4000,
                3000,
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
            ) shouldBe expectedLandscape
            aspectRatioWithExifOrientation(4000, 3000, ExifInterface.ORIENTATION_ROTATE_180) shouldBe expectedLandscape
            aspectRatioWithExifOrientation(
                4000,
                3000,
                ExifInterface.ORIENTATION_FLIP_VERTICAL,
            ) shouldBe expectedLandscape

            aspectRatioWithExifOrientation(4000, 3000, ExifInterface.ORIENTATION_ROTATE_90) shouldBe expectedPortrait
            aspectRatioWithExifOrientation(4000, 3000, ExifInterface.ORIENTATION_ROTATE_270) shouldBe expectedPortrait
            aspectRatioWithExifOrientation(4000, 3000, ExifInterface.ORIENTATION_TRANSPOSE) shouldBe expectedPortrait
            aspectRatioWithExifOrientation(4000, 3000, ExifInterface.ORIENTATION_TRANSVERSE) shouldBe expectedPortrait

            aspectRatioWithExifOrientation(
                0,
                3000,
                ExifInterface.ORIENTATION_ROTATE_90,
            ) shouldBe GALLERY_DEFAULT_ASPECT_RATIO
            aspectRatioWithExifOrientation(
                4000,
                -1,
                ExifInterface.ORIENTATION_NORMAL,
            ) shouldBe GALLERY_DEFAULT_ASPECT_RATIO
        }

        test("aspectFlow updates incrementally and evicts oldest entries beyond maxEntries") {
            runTest {
                GalleryImageDimensionResolver.clearSharedCache()
                try {
                    val img1 = "https://example.com/lru-1.jpg"
                    val img2 = "https://example.com/lru-2.jpg"
                    val img3 = "https://example.com/lru-3.jpg"
                    val resolver = GalleryImageDimensionResolver(contentResolver = mockk(), maxEntries = 2)

                    resolver.resolve(img1) shouldBe GALLERY_DEFAULT_ASPECT_RATIO
                    resolver.resolve(img2) shouldBe GALLERY_DEFAULT_ASPECT_RATIO
                    resolver.resolve(img3) shouldBe GALLERY_DEFAULT_ASPECT_RATIO

                    val snapshot = resolver.aspectFlow.value
                    snapshot.size shouldBe 2
                    snapshot shouldNotContainKey img1
                    snapshot shouldContainKey img2
                    snapshot shouldContainKey img3
                } finally {
                    GalleryImageDimensionResolver.clearSharedCache()
                }
            }
        }
    }
}
