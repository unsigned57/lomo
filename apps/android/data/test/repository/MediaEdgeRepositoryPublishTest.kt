package com.lomo.data.repository

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import app.cash.turbine.test
import com.lomo.data.engine.media.MediaPort
import com.lomo.data.engine.media.MediaPromotePlan
import com.lomo.data.engine.media.MediaSourceKind
import com.lomo.data.engine.media.MediaStageLease
import com.lomo.data.engine.media.MediaStageOwnerKind
import com.lomo.data.engine.media.MediaStageRecord
import com.lomo.data.engine.media.MediaStagedFacts
import com.lomo.data.engine.media.PendingMediaStageRegistry
import com.lomo.data.source.MediaStorageDataSource
import com.lomo.data.source.MediaStorageSelection
import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.ImageLocationIndex
import com.lomo.domain.model.ImageLocationSnapshot
import com.lomo.domain.model.MediaEntryId
import com.lomo.domain.model.MediaImageDescriptor
import com.lomo.domain.model.MemoCreateDraft
import com.lomo.domain.model.MemoEditDraft
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAttachmentDirectories
import com.lomo.domain.model.WorkspaceAuthority
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.repository.MemoCreateDraftRepository
import com.lomo.domain.repository.MemoEditDraftRepository
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.io.path.createTempDirectory

class MediaEdgeRepositoryPublishTest : DataFunSpec() {
    init {
        test("an on-demand image lookup publishes a revoked SAF grant to the existing observer") {
            runTest {
                val stage = createTempDirectory("lomo-media-saf-lookup-").toFile()
                try {
                    val selection = StorageLocation("content://provider/tree/notes")
                    val image = StorageLocation("content://provider/document/photo")
                    val key = MediaEntryId("images/photo.png")
                    var revoked = false
                    val repository = mediaEdgeRepository(
                        stage,
                        activeMount = MutableStateFlow(yearlyMount(selection)),
                        committedLocation = { path ->
                            if (revoked) throw SecurityException("tree grant revoked")
                            image.takeIf { path == key.raw }
                        },
                    )

                    repository.observeImageLocations().test {
                        val first = awaitItem()
                        val ready = if (first is ImageLocationSnapshot.Loading) {
                            awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                        } else {
                            first.shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                        }
                        val index = requireNotNull(ready.index)
                        index.find(key.raw, basename = false).getValue(key).location shouldBe image

                        revoked = true
                        index.find(key.raw, basename = false) shouldBe emptyMap()
                        awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Unavailable>().code shouldBe
                            "saf_grant_revoked"
                    }
                } finally {
                    stage.deleteRecursively()
                }
            }
        }

        test("a bare SAF image waits for nested media candidates and reports duplicates") {
            runTest {
                val stage = createTempDirectory("lomo-saf-media-alias-").toFile()
                try {
                    val tree = StorageLocation("content://provider/tree/notes")
                    val nested = MediaEntryId("2026/media/shared.png")
                    val unique = MediaEntryId("2026/media/unique.png")
                    val chosen = MediaEntryId("shared.png")
                    val nestedLocation = "content://provider/document/nested"
                    val uniqueLocation = "content://provider/document/unique"
                    val rootLocation = StorageLocation("content://provider/document/root")
                    val source = ImageInventory().apply {
                        workspaceImageLocations[tree.raw] = mapOf(
                            nested.raw to nestedLocation,
                            unique.raw to uniqueLocation,
                        )
                    }
                    val repository = mediaEdgeRepository(
                        stage,
                        mediaStorage = source,
                        activeMount = MutableStateFlow(yearlyMount(tree)),
                        committedLocation = { path ->
                            when (path) {
                                chosen.raw -> rootLocation
                                nested.raw -> StorageLocation(nestedLocation)
                                else -> null
                            }
                        },
                    )

                    repository.observeImageLocations().test {
                        val first = awaitItem()
                        val opening = if (first is ImageLocationSnapshot.Loading) awaitItem() else first
                        val beforeScan = requireNotNull(opening.shouldBeInstanceOf<ImageLocationSnapshot.Ready>().index)
                        beforeScan.find(
                            nested.raw,
                            basename = false,
                        ).getValue(nested).location.raw shouldBe nestedLocation
                        beforeScan.find(chosen.raw, basename = true) shouldBe emptyMap()

                        val indexed = requireNotNull(
                            awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>().index,
                        )
                        indexed.find(chosen.raw, basename = true).mapValues { it.value.location.raw } shouldBe
                            mapOf(nested to nestedLocation, chosen to rootLocation.raw)
                        indexed.find(
                            "unique.png",
                            basename = true,
                        ).getValue(unique).location.raw shouldBe uniqueLocation
                        indexed.find("missing.png", basename = true) shouldBe emptyMap()
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    stage.deleteRecursively()
                }
            }
        }

        test("a picker video with a numeric URI receives an MP4 hint and keeps its draft media path") {
            val cache = createTempDirectory("lomo-video-").toFile()
            mockkStatic(Uri::class)
            try {
                val source = StorageLocation("content://picker/media/42")
                val uri = mockk<Uri>()
                val context = mockk<Context>()
                val resolver = mockk<ContentResolver>()
                every { Uri.parse(source.raw) } returns uri
                every { context.cacheDir } returns cache
                every { context.contentResolver } returns resolver
                every { resolver.getType(uri) } returns "video/mp4"
                every { resolver.openInputStream(uri) } returns ByteArrayInputStream(byteArrayOf(1, 2, 3))
                val draft = DraftId("video-draft")
                val port = mockk<MediaPort>()
                val staged = stagedFacts("b".repeat(64)).copy(
                    mime = "video/mp4",
                    stagingPath = File(cache, "staged").absolutePath,
                    humanNameHint = "42.mp4",
                    suggestedFinalRelativePath = "media/42.mp4",
                )
                every {
                    port.stageMedia(
                        cache.absolutePath,
                        MediaSourceKind.StagedTemp,
                        match { it.endsWith(".mp4") },
                        "42.mp4",
                    )
                } returns staged
                every { port.recordStageLease(staged, MediaStageOwnerKind.Draft, draft.value) } returns
                    MediaStageRecord(
                        "clip", staged.digest, staged.size, staged.mime, staged.stagingPath,
                        staged.humanNameHint, staged.suggestedFinalRelativePath,
                        listOf(MediaStageLease("clip", MediaStageOwnerKind.Draft, draft.value)), true,
                    )
                val repository = mediaEdgeRepository(cache, mediaPort = port, context = context)
                repository.importImage(source, draft) shouldBe StorageLocation("media/42.mp4")
                checkNotNull(cache.list()).toList() shouldBe emptyList()
            } finally {
                unmockkStatic(Uri::class)
                cache.deleteRecursively()
            }
        }

        test("an interrupted image import releases its partial cache copy") {
            runTest {
                val cache = createTempDirectory("lomo-image-stage-").toFile()
                mockkStatic(Uri::class)
                try {
                    val uriString = "content://photos/selected.jpg"
                    val uri = mockk<Uri>()
                    every { Uri.parse(uriString) } returns uri
                    val context = mockk<Context>()
                    val resolver = mockk<ContentResolver>()
                    every { context.cacheDir } returns cache
                    every { context.contentResolver } returns resolver
                    val prefix = ByteArrayInputStream(byteArrayOf(1, 2, 3))
                    every { resolver.openInputStream(uri) } returns object : InputStream() {
                        override fun read(): Int = error("image staging should read in chunks")

                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            val read = prefix.read(bytes, offset, length)
                            if (read < 0) throw IOException("photo provider disconnected")
                            return read
                        }
                    }
                    val repository = mediaEdgeRepository(cache, context = context)

                    shouldThrow<IOException> {
                        repository.importImage(StorageLocation(uriString), DraftId("photo-draft"))
                    }.message shouldBe "photo provider disconnected"
                    checkNotNull(cache.list()).toList() shouldBe emptyList()
                } finally {
                    unmockkStatic(Uri::class)
                    cache.deleteRecursively()
                }
            }
        }

        test(
            "given inventory predates a new file when its commit receipt arrives then the file publishes without another scan",
        ) {
            runTest {
                val workspace = createTempDirectory("lomo-image-receipt-").toFile()
                try {
                    val mounted = MutableStateFlow(
                        imageMount(StorageLocation(workspace.path), image = "/selected-images"),
                    )
                    val committed = File(workspace, "images/a.png")
                    var scans = 0
                    val storage = object : MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) {
                            scans += 1
                        }
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        mediaStorage = storage,
                        activeMount = mounted,
                    )
                    repository.readyImageLocations().test {
                        val id = MediaEntryId("images/a.png")
                        awaitItem() shouldBe emptyMap()
                        requireNotNull(committed.parentFile).mkdirs()
                        committed.writeBytes(byteArrayOf(1, 2, 3))
                        mounted.value = mounted.value.copy(
                            authority = requireNotNull(mounted.value.authority).copy(projectionRevision = 1uL),
                            freshness = ProjectionFreshness.Verified(1uL),
                        )
                        repository.publishCommittedMedia(
                            listOf(MediaPromotePlan("receipt", stagedFacts("f".repeat(64)), id.raw)),
                        ) { listOf(id.raw) }
                        awaitItem().getValue(id).contentId shouldBe "f".repeat(64)
                        scans shouldBe 1
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }
        test(
            "given a receipt from a previous binding generation when the same workspace changes image roots then the old location is discarded",
        ) {
            runTest {
                val workspace = createTempDirectory("lomo-media-generation-").toFile()
                try {
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/old-images"))
                    val source = ImageInventory()
                    val repository = mediaEdgeRepository(workspace, mediaStorage = source, activeMount = mounted)
                    repository.readyImageLocations().test {
                        awaitItem() shouldBe emptyMap()
                        File(workspace, "images/old.png").apply {
                            requireNotNull(parentFile).mkdirs()
                            writeBytes(byteArrayOf(1, 2, 3))
                        }
                        val id = MediaEntryId("images/old.png")
                        repository.publishCommittedMedia(
                            listOf(MediaPromotePlan("old-receipt", stagedFacts("e".repeat(64)), id.raw)),
                        ) { listOf(id.raw) }
                        awaitItem().getValue(id).contentId shouldBe "e".repeat(64)

                        mounted.value = imageMount(root, generation = 2, image = "/new-images")
                        awaitItem() shouldBe emptyMap()
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }
        test(
            "given a failed scan when the same selection is refreshed then the subscription retries and returns Ready",
        ) {
            runTest {
                val workspace = createTempDirectory("lomo-image-retry-").toFile()
                try {
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/images"))
                    var unavailable = true
                    val storage = object : MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) {
                            if (unavailable) throw java.io.IOException("provider unavailable")
                            visit("photo.png", "file:///images/photo.png")
                        }
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        mediaStorage = storage,
                        activeMount = mounted,
                    )
                    repository.observeImageLocations().test {
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Unavailable>()
                        unavailable = false
                        repository.refreshImageLocations()
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                            .observedEntries().getValue(
                                MediaEntryId("photo.png"),
                            ).location.raw shouldBe "file:///images/photo.png"
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }
        test("given an unfinished old directory scan when another is selected then only the new snapshot publishes") {
            runTest {
                val workspace = createTempDirectory("lomo-image-cancel-").toFile()
                try {
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/old"))
                    val entered = CompletableDeferred<Unit>()
                    val cancelled = CompletableDeferred<Unit>()
                    val oldListing = CompletableDeferred<List<Pair<String, String>>>()
                    val storage = object : MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) {
                            if (selection.imageLocation == "/old") {
                                entered.complete(Unit)
                                try {
                                    oldListing.await().forEach { (path, location) -> visit(path, location) }
                                    return
                                } finally {
                                    cancelled.complete(Unit)
                                }
                            }
                            visit("new.png", "file:///new/new.png")
                        }
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        mediaStorage = storage,
                        activeMount = mounted,
                    )
                    repository.observeImageLocations().test {
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        entered.await()
                        mounted.value = imageMount(root, generation = 2, image = "/new")
                        cancelled.await()
                        awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                            .observedEntries().keys shouldBe setOf(MediaEntryId("new.png"))
                        oldListing.complete(listOf("old.png" to "file:///old/old.png"))
                        expectNoEvents()
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }
        test(
            "given a directory scan fails when another directory is selected then the existing subscription recovers",
        ) {
            runTest {
                val workspace = createTempDirectory("lomo-image-recovery-").toFile()
                try {
                    val source = ImageInventory()
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/images/first"))
                    var failure: java.io.IOException? = null
                    val storage = object : MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) {
                            failure?.let { throw it }
                            source.visitImageFiles(selection, visit)
                        }
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        mediaStorage = storage,
                        activeMount = mounted,
                    )
                    repository.observeImageLocations().test {
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>().observedEntries() shouldBe
                            emptyMap()
                        failure = java.io.IOException("Selected image directory listing is incomplete")
                        mounted.value = imageMount(root, generation = 2, image = "/images/unavailable")
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        val unavailable = awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Unavailable>()
                        unavailable.diagnostic shouldBe "Selected image directory listing is incomplete"
                        failure = null
                        source.imageLocations["recovered.png"] = "file:///images/final/recovered.png"
                        mounted.value = imageMount(root, generation = 3, image = "/images/final")
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>().observedEntries().getValue(
                            MediaEntryId("recovered.png"),
                        ).location.raw shouldBe
                            "file:///images/final/recovered.png"
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }
        test(
            "given activation precedes preference commit when images are observed then only the installed workspace supplies files",
        ) {
            runTest {
                val stage = createTempDirectory("lomo-workspace-image-binding-").toFile()
                try {
                    val first = StorageLocation("content://provider/tree/first")
                    val second = StorageLocation("content://provider/tree/second")
                    val source = ImageInventory()
                    source.workspaceImageLocations[first.raw] = mapOf(
                        "media/a.png" to "content://provider/document/first-a",
                    )
                    source.workspaceImageLocations[second.raw] = mapOf(
                        "media/b.png" to "content://provider/document/second-b",
                    )
                    val installed = MutableStateFlow(imageMount(first, image = first.raw))
                    val repository = mediaEdgeRepository(stage, mediaStorage = source, activeMount = installed)
                    repository.readyImageLocations().test {
                        awaitItem().keys shouldBe setOf(MediaEntryId("media/a.png"))
                        installed.value = imageMount(second, image = second.raw)
                        awaitItem().keys shouldBe setOf(MediaEntryId("media/b.png"))
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    stage.deleteRecursively()
                }
            }
        }

        test(
            "given saf workspace without image directory when refreshing then filesystem is not queried",
        ) {
            runTest {
                val stage = createTempDirectory("lomo-saf-no-img-").toFile()
                try {
                    val safRoot = StorageLocation("content://provider/tree/notes")
                    val port = mockk<MediaPort>()
                    val repository = mediaEdgeRepository(
                        stage,
                        mediaPort = port,
                        activeMount = MutableStateFlow(imageMount(safRoot, image = null)),
                    )

                    repository.refreshImageLocations()

                    repository.readyImageLocations().first() shouldBe emptyMap()
                } finally {
                    stage.deleteRecursively()
                }
            }
        }

        test("given a commit path containing URI syntax when published then its URI decodes to the exact file") {
            val workspace = createTempDirectory(prefix = "lomo media ").toFile()
            try {
                val file = File(workspace, "media/photo #1.png").apply {
                    requireNotNull(parentFile).mkdirs()
                    writeBytes(byteArrayOf(1, 2, 3))
                }
                val repository = mediaEdgeRepository(workspace)
                repository.publishCommittedMedia(
                    listOf(MediaPromotePlan("commit", stagedFacts("c".repeat(64)), "media/photo #1.png")),
                ) { listOf("media/photo #1.png") }
                val raw = repository.readyImageLocations().first().getValue(
                    MediaEntryId("media/photo #1.png"),
                ).location.raw
                java.net.URI(raw).path shouldBe file.absolutePath
                raw.contains("%20") shouldBe true
                raw.contains("%23") shouldBe true
            } finally {
                workspace.deleteRecursively()
            }
        }

        test(
            "given a changed image directory when locations are observed then the new directory replaces old bare names",
        ) {
            runTest {
                val workspace = createTempDirectory(prefix = "lomo-media-roots-").toFile()
                try {
                    val source = ImageInventory()
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/images/old"))
                    source.imageLocations["photo.png"] = "file:///images/old/photo.png"
                    val repository = mediaEdgeRepository(workspace, mediaStorage = source, activeMount = mounted)
                    repository.readyImageLocations().test {
                        awaitItem()[MediaEntryId("photo.png")]?.location?.raw shouldBe "file:///images/old/photo.png"
                        source.imageLocations.clear()
                        source.imageLocations["new.png"] = "file:///images/new/new.png"
                        mounted.value = imageMount(root, generation = 2, image = "/images/new")
                        val changed = awaitItem()
                        changed[MediaEntryId("photo.png")] shouldBe null
                        changed[MediaEntryId("new.png")]?.location?.raw shouldBe "file:///images/new/new.png"
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }

        test("given a SAF commit when promoted media publishes then the provider location replaces the stage preview") {
            val workspace = createTempDirectory(prefix = "lomo-media-saf-publish-").toFile()
            val finalLocation = StorageLocation("content://provider/tree/root/document/opaque-image-id")
            val repository = mediaEdgeRepository(workspace, committedLocation = { finalLocation }, directRoot = null)

            repository.publishCommittedMedia(
                listOf(MediaPromotePlan("op-saf", stagedFacts("d".repeat(64)), "media/img_1.png")),
            ) { listOf("media/img_1.png") }

            val descriptor = repository.readyImageLocations().first()[MediaEntryId("media/img_1.png")]
            descriptor shouldNotBe null
            descriptor!!.location shouldBe finalLocation
            descriptor.contentId shouldBe "d".repeat(64)
        }

        test("commit publish replaces the staged preview with the final location and content id") {
            val workspace = createTempDirectory(prefix = "lomo-media-publish-").toFile()
            val mediaDir = File(workspace, "media").apply { mkdirs() }
            val finalFile = File(mediaDir, "img_1.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val repository = mediaEdgeRepository(workspace)

            repository.publishCommittedMedia(
                listOf(
                    MediaPromotePlan(
                        operationId = "op-1",
                        staged = stagedFacts(digest = "a".repeat(64)),
                        finalRelativePath = "media/img_1.png",
                    ),
                ),
            ) { listOf("media/img_1.png") }

            val descriptor = repository.readyImageLocations().first()[MediaEntryId("media/img_1.png")]
            descriptor shouldNotBe null
            descriptor!!.location.raw shouldBe "file://${finalFile.absolutePath}"
            descriptor.contentId shouldBe "a".repeat(64)
        }

        test("commit publish skips a plan whose final file does not exist") {
            val workspace = createTempDirectory(prefix = "lomo-media-publish-").toFile()
            File(workspace, "media").mkdirs()
            val repository = mediaEdgeRepository(workspace)

            repository.publishCommittedMedia(
                listOf(
                    MediaPromotePlan(
                        operationId = "op-2",
                        staged = stagedFacts(digest = "b".repeat(64)),
                        finalRelativePath = "media/missing.png",
                    ),
                ),
            ) { listOf("media/missing.png") }

            repository.readyImageLocations().first()[MediaEntryId("media/missing.png")] shouldBe null
        }

        test(
            "given committed media under one workspace when the active workspace changes then those entries are served only while that workspace is active",
        ) {
            val workspaceA = createTempDirectory(prefix = "lomo-media-ws-a-").toFile()
            val workspaceB = createTempDirectory(prefix = "lomo-media-ws-b-").toFile()
            try {
                val finalFile =
                    File(workspaceA, "media/img_1.png").apply {
                        requireNotNull(parentFile).mkdirs()
                        writeBytes(byteArrayOf(1, 2, 3))
                    }
                val active = MutableStateFlow(imageMount(StorageLocation(workspaceA.absolutePath)))
                val repository = mediaEdgeRepository(workspaceA, activeMount = active)
                val entry = MediaEntryId("media/img_1.png")
                repository.publishCommittedMedia(
                    listOf(MediaPromotePlan("op-ws", stagedFacts("e".repeat(64)), "media/img_1.png")),
                ) { listOf(entry.raw) }
                repository.readyImageLocations().first()[entry]?.location?.raw shouldBe
                    "file://${finalFile.absolutePath}"

                // A same-named reference in another workspace must not borrow this location.
                active.value = imageMount(StorageLocation(workspaceB.absolutePath))
                repository.readyImageLocations().first()[entry] shouldBe null

                // The committing workspace serves its own receipt again once it is active.
                active.value = imageMount(StorageLocation(workspaceA.absolutePath))
                repository.readyImageLocations().first()[entry]?.contentId shouldBe "e".repeat(64)
            } finally {
                workspaceA.deleteRecursively()
                workspaceB.deleteRecursively()
            }
        }

        test(
            "given Revalidating or Retained mount with no staged records when releaseDraftLeases runs then it returns without failing on write lease",
        ) {
            runTest {
                val workspace = createTempDirectory(prefix = "lomo-media-revalidating-").toFile()
                try {
                    val readiness = com.lomo.data.testing.fakes.FakeEngineReadinessRepository()
                    readiness.publishProjectionFreshness(ProjectionFreshness.Revalidating(0uL))
                    val lease = ProcessWorkspaceMutationLease(readiness)
                    val mountFlow = readiness.mount
                    val repository = MediaEdgeRepository(
                        dependencies =
                        MediaEdgeRepositoryDependencies(
                            context = mockk(),
                            indexImages = { error("location reads are not exercised") },
                            mediaPort = NoOpMediaPort(),
                            workspaceMount = mountFlow,
                            committedLocation = { null },
                            stageRoot = { workspace.absolutePath },
                            writeLease = lease,
                            createDraftRepository = EmptyCreateDrafts(),
                            editDraftRepository = EmptyEditDrafts(),
                        ),
                        pendingStages = PendingMediaStageRegistry(NoOpMediaPort()) { workspace.absolutePath },
                    )

                    shouldNotThrowAny {
                        repository.releaseDraftLeases(DraftId("draft-empty"))
                    }

                    readiness.publishProjectionFreshness(ProjectionFreshness.Retained(0uL))
                    readiness.publish(
                        EngineReadiness.ReadOnlyRecovery(
                            category = com.lomo.domain.model.EngineFailureCategory.STORAGE,
                            code = "metadata_enumeration_loading",
                            retryDisposition = com.lomo.domain.model.EngineRetryDisposition.TRANSIENT,
                            diagnostic = "loading",
                        ),
                    )

                    shouldNotThrowAny {
                        repository.releaseDraftLeases(DraftId("draft-empty-retained"))
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given yearly workspace when observing locations then nested media subtree populates inventory",
        ) {
            runTest {
                val workspace = createTempDirectory(prefix = "lomo-direct-inventory-").toFile()
                try {
                    val nested = File(workspace, "2026/media").apply { mkdirs() }
                    val nestedFile = File(nested, "pic.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                    val source = ImageInventory().apply {
                        workspaceImageLocations[workspace.path] = mapOf(
                            "2026/media/pic.png" to nestedFile.toPath().toUri().toASCIIString(),
                        )
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        mediaStorage = source,
                        activeMount = MutableStateFlow(yearlyMount(StorageLocation(workspace.path))),
                    )

                    val entries = repository.readyImageLocations().first()
                    entries.keys shouldBe setOf(MediaEntryId("2026/media/pic.png"))
                    entries.getValue(MediaEntryId("2026/media/pic.png")).location.raw shouldBe
                        nestedFile.toPath().toUri().toASCIIString()
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given yearly workspace when nested media is deleted externally " +
                "then refreshImageLocations clears it",
        ) {
            runTest {
                val workspace = createTempDirectory(prefix = "lomo-direct-refresh-").toFile()
                try {
                    val nested = File(workspace, "2026/media").apply { mkdirs() }
                    val nestedFile = File(nested, "pic.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                    var inventory: Map<String, String> = mapOf(
                        "2026/media/pic.png" to nestedFile.toPath().toUri().toASCIIString(),
                    )
                    val storage = object : MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) = inventory.forEach(visit)
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        mediaStorage = storage,
                        activeMount = MutableStateFlow(yearlyMount(StorageLocation(workspace.path))),
                    )

                    repository.observeImageLocations().test {
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        val initialReady = awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                        initialReady.observedEntries().keys shouldBe setOf(MediaEntryId("2026/media/pic.png"))

                        nestedFile.delete() shouldBe true
                        inventory = emptyMap()
                        repository.refreshImageLocations()

                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        val refreshedReady = awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                        refreshedReady.observedEntries() shouldBe emptyMap()
                        cancelAndIgnoreRemainingEvents()
                    }
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }
    }

    private fun mediaEdgeRepository(
        workspace: File,
        mediaPort: MediaPort = NoOpMediaPort(),
        committedLocation: (String) -> StorageLocation? = { path ->
            File(workspace, path).takeIf { it.isFile }?.let { StorageLocation(it.toPath().toUri().toASCIIString()) }
        },
        directRoot: String? = workspace.absolutePath,
        activeMount: StateFlow<WorkspaceMount> = MutableStateFlow(
            directRoot?.let { yearlyMount(StorageLocation(it)) } ?: imageMount(null),
        ),
        mediaStorage: MediaStorageDataSource = ImageInventory(),
        context: Context = mockk(),
    ): MediaEdgeRepository = MediaEdgeRepository(
        dependencies =
        MediaEdgeRepositoryDependencies(
            context = context,
            indexImages = { selection ->
                val entries = buildMap {
                    mediaStorage.visitImageFiles(selection) { path, location ->
                        put(MediaEntryId(path), MediaImageDescriptor(StorageLocation(location), null))
                    }
                }
                TestMediaLocationIndex(entries)
            },
            mediaPort = mediaPort,
            workspaceMount = activeMount,
            committedLocation = committedLocation,
            stageRoot = { workspace.absolutePath },
            writeLease = alwaysWritableWorkspaceMutationLease(),
            createDraftRepository = EmptyCreateDrafts(),
            editDraftRepository = EmptyEditDrafts(),
        ),
        pendingStages = PendingMediaStageRegistry(mediaPort) { workspace.absolutePath },
    )

    private class EmptyCreateDrafts : MemoCreateDraftRepository {
        override suspend fun read(): MemoCreateDraft? = null

        override suspend fun write(draft: MemoCreateDraft) = error("draft writes are not exercised")

        override suspend fun clear() = error("draft clears are not exercised")
    }

    private class EmptyEditDrafts : MemoEditDraftRepository {
        override suspend fun read(): MemoEditDraft? = null

        override suspend fun write(draft: MemoEditDraft) = error("draft writes are not exercised")

        override suspend fun clear(memoId: String) = error("draft clears are not exercised")
    }

    private fun stagedFacts(digest: String): MediaStagedFacts = MediaStagedFacts(
        digest = digest,
        size = 3,
        mime = "image/png",
        stagingPath = "/stage/img_1.png",
        humanNameHint = "img_1.png",
        suggestedFinalRelativePath = "media/img_1.png",
    )
}

private fun com.lomo.domain.repository.MediaRepository.readyImageLocations() =
    observeImageLocations().filterIsInstance<ImageLocationSnapshot.Ready>().map { it.observedEntries() }

private fun yearlyMount(root: StorageLocation) = imageMount(root).copy(
    attachments = WorkspaceAttachmentDirectories(root, root, yearly = true),
)

private fun imageMount(location: StorageLocation?, generation: Long = 1, image: String? = null): WorkspaceMount =
    WorkspaceMount(
        readiness = if (location == null) EngineReadiness.AwaitingWorkspaceSelection else EngineReadiness.Ready,
        location = location,
        authority = location?.let { WorkspaceAuthority(it.raw, generation, 0uL) },
        freshness = if (location == null) ProjectionFreshness.Unavailable else ProjectionFreshness.Verified(0uL),
        attachments = WorkspaceAttachmentDirectories(images = image?.let(::StorageLocation)),
    )

private class TestMediaLocationIndex(val entries: Map<MediaEntryId, MediaImageDescriptor>) : ImageLocationIndex {
    override fun find(path: String, basename: Boolean): Map<MediaEntryId, MediaImageDescriptor> = entries.filterKeys {
        if (basename) it.raw.substringAfterLast('/') == path else it.raw == path
    }
}

private fun ImageLocationSnapshot.Ready.observedEntries(): Map<MediaEntryId, MediaImageDescriptor> =
    (index as? TestMediaLocationIndex)?.entries.orEmpty() + entries

private class ImageInventory : MediaStorageDataSource {
    val imageLocations = mutableMapOf<String, String>()
    val workspaceImageLocations = mutableMapOf<String, Map<String, String>>()

    override suspend fun visitImageFiles(selection: MediaStorageSelection, visit: (String, String) -> Unit) {
        (workspaceImageLocations[selection.workspaceLocation] ?: imageLocations).forEach(visit)
    }
}
