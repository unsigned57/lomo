package com.lomo.app.feature.main

import android.net.Uri
import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.ImageLocationIndex
import com.lomo.domain.model.ImageLocationQuery
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentMapOf
import java.io.File
import kotlin.io.path.createTempDirectory

/*
 * Behavior Contract:
 * Capability: Bare image names use the selected directory; qualified paths retain workspace identity and absent selection preserves unique-claim lookup.
 * Owning layer / priority: MemoUiImageContentResolver; app; P1.
 * Scenarios:
 * - Given an explicit image directory and an old workspace claimant, when resolving a bare name, then only the selected directory answers.
 * - Given no selected directory, when multiple managed files claim a basename, then it stays unresolved.
 * - Given qualified or escaping paths, when resolving, then directory identity and traversal rejection are preserved.
 * - Given changed content identities, when resolving, then content-keyed cache results change.
 * - Given an ImmutableMap instance, when looking up bare basenames repeatedly, then the managed basename index hits cache without re-scanning keys.
 * Observable outcomes: returned locations, emitted paging/map state, retained identities, cache reuse counts, and surfaced errors.
 * TDD proof: target/lomo/reports/manual/media-toolbar-search/image-red.log: expected selected photo.png path but received raw photo.png; image-space-red.log rejects duplicate URI/disk claims for a path with spaces; GREEN image-green.log: 11/11.
 * Excludes: physical device timing, Compose pixel styling and remote provider behavior.
 * Test Change Justification:
 * Reason category: domain invariant correction (remove O(N) walkTopDown on UI probe path).
 * Old behavior/assertion being replaced: nested managed file test assumed `imageMap = MediaLocations()` would walk `media/` recursively.
 * Why old assertion is no longer correct: nested media files are indexed by the storage inventory into `imageMap`; walking up to 500k files synchronously on every bare-basename resolution causes UI hangs.
 * Coverage preserved by: nested managed files still resolve cleanly through `imageMap`, direct `media/<name>` probes stay tested, and a new regression asserts nested files are not recursively walked when `imageMap` is empty.
 * Why this is not fitting the test to the implementation: production Direct and SAF inventories populate `imageMap` for nested media files; UI probing only checks O(1) direct paths.
 */
class MemoUiImageContentResolverTest : AppFunSpec() {
    init {
        test("a page prefetch resolves each spelling once and retains newer draft claims") {
            val path = "media/next.png"
            val staged = "file:///stage/next.png".testUri()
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
                    imageMap = MediaLocations(mapOf("photo.png" to uri.testUri())),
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
                    imageMap = MediaLocations(mapOf("media/photo.png" to old.toURI().toString().testUri())),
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
                    rootPath = directory.absolutePath,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(),
                )
            file.delete()
            val second =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("img_1.png"),
                    rootPath = directory.absolutePath,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(),
                )

            first.single() shouldBe file.absolutePath
            second.single() shouldBe first.single()
            directory.delete()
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
                    imageMap = MediaLocations(mapOf("img_1.png" to "$location#lomo-cid=${"a".repeat(64)}".testUri())),
                )
            val second =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("img_1.png"),
                    rootPath = directory.absolutePath,
                    imagePath = directory.absolutePath,
                    imageMap = MediaLocations(mapOf("img_1.png" to "$location#lomo-cid=${"b".repeat(64)}".testUri())),
                )

            first.single() shouldNotBe second.single()
            first.single() shouldContain "lomo-cid=${"a".repeat(64)}"
            second.single() shouldContain "lomo-cid=${"b".repeat(64)}"
            directory.delete()
        }

        test("bare basename resolves the unique nested managed file from image inventory") {
            val directory = createTempDirectory(prefix = "lomo-image-nested-").toFile()
            val nested = File(directory, "media/photos").apply { mkdirs() }
            val file = File(nested, "pic.png").apply { writeText("pixel") }
            val mapped = file.toURI().toString().testUri()
            val resolver = MemoUiImageContentResolver()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(mapOf("media/photos/pic.png" to mapped)),
                )

            resolved.single() shouldBe mapped.toString()
            directory.deleteRecursively()
        }

        test("bare basename does not recursively walk media directory when absent from imageMap") {
            val directory = createTempDirectory(prefix = "lomo-image-no-walk-").toFile()
            val nested = File(directory, "media/photos").apply { mkdirs() }
            File(nested, "pic.png").apply { writeText("pixel") }
            val resolver = MemoUiImageContentResolver()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(),
                )

            resolved.single() shouldBe File(directory, "pic.png").absolutePath
            directory.deleteRecursively()
        }

        test("same basename at workspace root and nested managed media inventory fails closed") {
            val directory = createTempDirectory(prefix = "lomo-image-nested-ambiguous-").toFile()
            val nested = File(directory, "media/photos").apply { mkdirs() }
            File(directory, "pic.png").apply { writeText("root") }
            val nestedFile = File(nested, "pic.png").apply { writeText("nested") }
            val resolver = MemoUiImageContentResolver()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(mapOf("media/photos/pic.png" to nestedFile.toURI().toString().testUri())),
                )

            resolved.single() shouldBe "pic.png"
            directory.deleteRecursively()
        }

        test("same basename at workspace root and managed media root fails closed instead of choosing one") {
            val directory = createTempDirectory(prefix = "lomo-image-ambiguous-").toFile()
            File(directory, "media").apply { mkdirs() }
            File(directory, "pic.png").apply { writeText("root") }
            File(directory, "media/pic.png").apply { writeText("a") }
            val resolver = MemoUiImageContentResolver()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(),
                )

            // Fail-closed: the raw destination answers — no directory wins.
            resolved.single() shouldBe "pic.png"
            directory.deleteRecursively()
        }

        test("unconfigured images directory is ignored when scanning for a bare basename") {
            val directory = createTempDirectory(prefix = "lomo-image-unconfigured-").toFile()
            File(directory, "media").apply { mkdirs() }
            File(directory, "images").apply { mkdirs() }
            val managedFile = File(directory, "media/pic.png").apply { writeText("a") }
            File(directory, "images/pic.png").apply { writeText("ignored") }
            val resolver = MemoUiImageContentResolver()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(),
                )

            resolved.single() shouldBe managedFile.absolutePath
            directory.deleteRecursively()
        }

        test("basename present in map and on disk under different directories fails closed") {
            val directory = createTempDirectory(prefix = "lomo-image-pool-").toFile()
            File(directory, "pic.png").apply { writeText("root") }
            val resolver = MemoUiImageContentResolver()
            val mapped = "file:///provider/media/pic.png".testUri()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(mapOf("media/pic.png" to mapped)),
                )

            resolved.single() shouldBe "pic.png"
            directory.deleteRecursively()
        }

        test("a map key outside the managed vocabulary never claims a bare basename") {
            val directory = createTempDirectory(prefix = "lomo-image-vocab-").toFile()
            val resolver = MemoUiImageContentResolver()
            val mapped = "file:///provider/docs/pic.png".testUri()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(mapOf("docs/pic.png" to mapped)),
                )

            // `docs/` is not a managed attachment root: the vocabulary, not the
            // map, bounds what a bare basename may claim. Missing falls back to
            // the root-relative display path — never the docs URI.
            resolved.single() shouldBe File(directory, "pic.png").absolutePath
            directory.deleteRecursively()
        }

        test("qualified destination reads verbatim even when the name exists elsewhere") {
            val directory = createTempDirectory(prefix = "lomo-image-qualified-").toFile()
            File(directory, "images").apply { mkdirs() }
            File(directory, "images/pic.png").apply { writeText("wrong-dir") }
            val resolver = MemoUiImageContentResolver()

            val resolved =
                resolver.resolveProjectedImageUrls(
                    imageUrls = listOf("media/pic.png"),
                    rootPath = directory.absolutePath,
                    imagePath = null,
                    imageMap = MediaLocations(),
                )

            // `media/pic.png` is an identity: it misses on disk and never
            // relocates to `images/pic.png`.
            resolved.single() shouldBe File(directory, "media/pic.png").absolutePath
            directory.deleteRecursively()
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
                        rootPath = directory.absolutePath,
                        imagePath = null,
                        imageMap = MediaLocations(),
                    )

                resolved.single() shouldBe "../escaped-${directory.name}.png"
            } finally {
                outside.delete()
                directory.deleteRecursively()
            }
        }

        test("per-path dependency signature only moves for the memo that references the changed image") {
            val imageMap =
                mapOf(
                    "img_a.png" to "file:///media/img_a.png#lomo-cid=${"a".repeat(64)}".testUri(),
                    "img_b.png" to "file:///media/img_b.png#lomo-cid=${"b".repeat(64)}".testUri(),
                )
            val beforeA = buildImageMapDependencySignatureForPaths(setOf("img_a.png"), MediaLocations(imageMap), false)
            val beforeB = buildImageMapDependencySignatureForPaths(setOf("img_b.png"), MediaLocations(imageMap), false)

            val changed =
                imageMap + ("img_a.png" to "file:///media/img_a.png#lomo-cid=${"c".repeat(64)}".testUri())
            val afterA = buildImageMapDependencySignatureForPaths(setOf("img_a.png"), MediaLocations(changed), false)
            val afterB = buildImageMapDependencySignatureForPaths(setOf("img_b.png"), MediaLocations(changed), false)

            afterA shouldNotBe beforeA
            afterB shouldBe beforeB
        }

        test("managed basename index hits cache across lookups on the same ImmutableMap instance") {
            val uriA = "file:///media/pic.png".testUri()
            val uriB = "file:///media/sub/other.png".testUri()
            val uriC = "file:///media/sub/third.png".testUri()
            val backing =
                persistentMapOf(
                    "media/pic.png" to uriA,
                    "media/sub/other.png" to uriB,
                )
            val countingMap = CountingImmutableMap(backing)
            val locations = MediaLocations(countingMap)

            imageLocationCandidates("pic.png", locations, false).keys.toList() shouldBe listOf("media/pic.png")
            imageLocationCandidates("other.png", locations, false).keys.toList() shouldBe listOf("media/sub/other.png")
            imageMapLookupSignature("pic.png", locations, false) shouldBe "media/pic.png=$uriA"
            countingMap.keysAccessCount shouldBe 1

            val nextMap = CountingImmutableMap(backing.putting("media/sub/third.png", uriC))
            imageLocationCandidates(
                "third.png",
                MediaLocations(nextMap),
                false,
            ).keys.toList() shouldBe listOf("media/sub/third.png")
            nextMap.keysAccessCount shouldBe 1
        }
    }
}

private class CountingImmutableMap(private val delegate: ImmutableMap<String, Uri>) :
    ImmutableMap<String, Uri> by delegate {
    var keysAccessCount = 0
        private set

    override val keys: ImmutableSet<String>
        get() {
            keysAccessCount += 1
            return delegate.keys
        }
}

private fun String.testUri(): Uri {
    val raw = this
    val uri = mockk<Uri>()
    every { uri.toString() } returns raw
    return uri
}
