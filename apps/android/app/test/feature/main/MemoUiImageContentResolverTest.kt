package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.testMemoUiMapper
import com.lomo.domain.model.ImageLocationIndex
import com.lomo.domain.model.ImageLocationQuery
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.model.Memo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.io.path.createTempDirectory

class MemoUiImageContentResolverTest : AppFunSpec() {
    init {
        test("gallery keeps the video path for playback when SAF maps it to an opaque document ID") {
            val url = "media/2026-01/clip.MOV#preview"
            MemoUiImageContentResolver().resolveProjectedImageUrls(
                imageUrls = listOf(url),
                rootPath = "content://provider/tree/root",
                imagePath = "content://provider/tree/pictures",
                imageMap = MediaLocations(mapOf(url to "content://provider/document/42")),
            ) shouldBe listOf(url)
        }

        test("a page prefetch resolves each spelling once and retains newer draft claims") {
            val path = "media/next.png"
            val staged = "file:///stage/next.png"
            val observedBatches = mutableListOf<List<ImageLocationQuery>>()
            val inventory = object : ImageLocationIndex {
                override fun find(path: String, basename: Boolean): Map<MediaEntryId, MediaImageDescriptor> =
                    error("page claims were already requested")

                override fun findBatch(
                    queries: List<ImageLocationQuery>,
                ): Map<ImageLocationQuery, Map<MediaEntryId, MediaImageDescriptor>> {
                    observedBatches.add(queries)
                    return emptyMap()
                }
            }
            val locations = MediaLocations(mapOf(path to staged), inventory)
            locations.prefetch(sequenceOf(path, "missing.png", path).flatMap(::imageLocationQueries), false)
            imageLocationCandidates(path, locations, false) shouldBe mapOf(path to staged)
            imageLocationCandidates("missing.png", locations, false) shouldBe emptyMap()
            observedBatches shouldBe listOf(
                listOf(ImageLocationQuery(path, false), ImageLocationQuery("missing.png", true)),
            )
        }

        test(
            "given a selected directory containing spaces when map and disk name the same file then they form one claim",
        ) {
            val selected = createTempDirectory(prefix = "lomo selected image ").toFile()
            try {
                val file = File(selected, "photo.png").apply { writeText("new") }
                val uri = "file://${file.absolutePath.replace(" ", "%20")}#lomo-cid=abc"
                val resolved = MemoUiImageContentResolver().resolveProjectedImageUrls(
                    imageUrls = listOf("photo.png"),
                    rootPath = null,
                    imagePath = selected.absolutePath,
                    imageMap = MediaLocations(mapOf("photo.png" to uri)),
                )
                resolved.single() shouldBe uri
            } finally {
                selected.deleteRecursively()
            }
        }

        test(
            "given a selected image directory when a bare name also exists in the workspace then the selected file is shown",
        ) {
            val workspace = createTempDirectory(prefix = "lomo-selected-image-").toFile()
            val selected = createTempDirectory(prefix = "lomo-selected-root-").toFile()
            try {
                File(workspace, "media").mkdirs()
                val old = File(workspace, "media/photo.png").apply { writeText("old") }
                val fresh = File(selected, "photo.png").apply { writeText("new") }
                val resolved = MemoUiImageContentResolver().resolveProjectedImageUrls(
                    imageUrls = listOf("photo.png"),
                    rootPath = workspace.absolutePath,
                    imagePath = selected.absolutePath,
                    imageMap = MediaLocations(mapOf("media/photo.png" to old.toURI().toString())),
                )
                resolved.single() shouldBe fresh.absolutePath
            } finally {
                workspace.deleteRecursively()
                selected.deleteRecursively()
            }
        }

        test("image path resolution reuses the materialized path after the file disappears") {
            val directory = createTempDirectory(prefix = "lomo-image-resolve-").toFile()
            val file = File(directory, "img_1.png").apply { writeText("pixel") }
            val resolver = MemoUiImageContentResolver()

            val first =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("img_1.png"),
                    rootPath = null,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(),
                )
            file.delete()
            val second =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("img_1.png"),
                    rootPath = null,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(),
                )

            first.single() shouldBe file.absolutePath
            second.single() shouldBe first.single()
            directory.deleteRecursively()
        }

        test("same path with different content ids resolves to different destinations") {
            val directory = createTempDirectory(prefix = "lomo-image-content-").toFile()
            val file = File(directory, "img_1.png").apply { writeText("pixel") }
            val resolver = MemoUiImageContentResolver()
            val location = "file://${file.absolutePath}"

            val first =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("img_1.png"),
                    rootPath = directory.absolutePath,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(mapOf("img_1.png" to "$location#lomo-cid=${"a".repeat(64)}")),
                )
            val second =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("img_1.png"),
                    rootPath = directory.absolutePath,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(mapOf("img_1.png" to "$location#lomo-cid=${"b".repeat(64)}")),
                )

            first.single() shouldNotBe second.single()
            first.single() shouldContain "lomo-cid=${"a".repeat(64)}"
            second.single() shouldContain "lomo-cid=${"b".repeat(64)}"
            directory.deleteRecursively()
        }

        test("bare basename resolves the unique nested managed file from image inventory") {
            val directory = createTempDirectory(prefix = "lomo-image-nested-").toFile()
            val nested = File(directory, "media/photos").apply { mkdirs() }
            val file = File(nested, "pic.png").apply { writeText("pixel") }
            val mapped = file.toURI().toString()
            val resolver = MemoUiImageContentResolver()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(mapOf("media/photos/pic.png" to mapped)),
                )

            resolved.single() shouldBe mapped
            directory.deleteRecursively()
        }

        test("without an image selection neither disk nor stale inventory supplies a workspace image") {
            val directory = createTempDirectory(prefix = "lomo-image-unselected-").toFile()
            try {
                val paths = listOf("pic.png", "images/pic.png", "media/pic.png", "2026/media/pic.png")
                val claims = paths.associateWith { path ->
                    val file = File(directory, path)
                    file.parentFile?.mkdirs()
                    file.writeText("private")
                    file.toURI().toString()
                }
                MemoUiImageContentResolver().resolveProjectedImageUrls(
                    imageUrls = paths,
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(claims),
                ) shouldBe paths
            } finally {
                directory.deleteRecursively()
            }
        }

        test("parent-directory escape never resolves outside the workspace") {
            val directory = createTempDirectory(prefix = "lomo-image-escape-").toFile()
            val outside = File(directory.parentFile, "escaped-${directory.name}.png")
            outside.writeText("outside")
            try {
                val resolver = MemoUiImageContentResolver()
                val resolved =
                    resolver.resolveProjectedImageUrls(
                        imageUrls = listOf("../escaped-${directory.name}.png"),
                        rootPath = null,
                        imagePath = directory.absolutePath,
                        imageMap = MediaLocations(),
                    )

                resolved.single() shouldBe "../escaped-${directory.name}.png"
            } finally {
                outside.delete()
                directory.deleteRecursively()
            }
        }

        test("conflicting claims on a bare filename are never resolved arbitrarily") {
            val locations = MediaLocations(
                mapOf(
                    "media/a/pic.png" to "file:///vault/media/a/pic.png",
                    "media/b/pic.png" to "file:///vault/media/b/pic.png",
                ),
            )
            MemoUiImageContentResolver().resolveProjectedImageUrls(
                listOf("pic.png", "media/b/pic.png"),
                "/vault",
                "/vault",
                locations,
            ) shouldBe listOf("pic.png", "file:///vault/media/b/pic.png")
        }

        test("an unselected image directory does not read even a stale provider index") {
            runTest {
                val stale = object : ImageLocationIndex {
                    override fun find(path: String, basename: Boolean): Map<MediaEntryId, MediaImageDescriptor> =
                        error("unselected inventory must not be read")
                }
                val note = Memo(
                    id = "unselected",
                    timestamp = 1L,
                    content = "photo",
                    rawContent = "photo",
                    dateKey = "2026_05_01",
                    imageUrls = listOf("images/photo.png"),
                )
                val cards = testMemoUiMapper().mapToUiModels(
                    listOf(note),
                    "/vault",
                    null,
                    MediaLocations(index = stale),
                )
                cards.single().imageUrls shouldBe listOf("images/photo.png")
            }
        }
    }
}
