package com.lomo.data.repository

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import app.cash.turbine.test
import com.lomo.data.engine.media.MediaPort
import com.lomo.data.engine.media.MediaPromotePlan
import com.lomo.data.engine.media.MediaStageLease
import com.lomo.data.engine.media.MediaStageOwnerKind
import com.lomo.data.engine.media.MediaStageRecord
import com.lomo.data.engine.media.MediaStagedFacts
import com.lomo.data.engine.media.PendingMediaStageRegistry
import com.lomo.data.source.MediaStorageSelection
import com.lomo.data.source.StorageRootType
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeFileDataSource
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

/*
 * Behavior Contract:
 * TDD proof (new receipt): target/lomo/reports/manual/directory-selection/receipt-red.log
 * times out after a successful new-file commit; verification-green.log covers immediate receipt publication,
 * no scan on projection-revision changes and rejection of receipts from a replaced binding generation.
 * Test Change Justification:
 * Reason category: verified media cache provenance.
 * Old behavior/assertion being replaced: fixtures supplied only the installed workspace path.
 * Why old assertion is no longer correct: attachment rebinds keep the same path but replace its native generation.
 * Coverage preserved by: prior root-scoping assertions remain; the fixture now publishes a coherent WorkspaceMount.
 * Why this is not fitting the test to the implementation: native commit receipts outrank older directory snapshots
 * only while their workspace binding remains installed.
 * Capability: Image-directory changes replace configured bare-name locations while commit receipts preserve qualified workspace content identities scoped to the workspace that committed them.
 * Owning layer / priority: MediaEdgeRepository; data platform adapter; P1.
 * Scenarios:
 * - Given engine activation before preferences commit, when images are observed, then only the installed workspace supplies locations.
 * - Given spaces or URI delimiters in image/recording paths, when displayed or finalized, then the URI round-trips to the exact file.
 * - Given an image-directory switch, when the map is observed, then new-directory entries appear and old bare entries disappear without an application restart.
 * - Given committed Direct or SAF media, when a receipt publishes, then its exact qualified path and digest replace the staging preview.
 * - Given a missing final location, when published, then no location is fabricated.
 * - Given commit receipts published under one workspace, when the engine installs another workspace, then those qualified entries are not served there and return once the committing workspace is active again.
 * Observable outcomes: returned locations, emitted paging/map state, retained identities and surfaced errors.
 * TDD proof: target/lomo/reports/manual/media-toolbar-search/media-red.log: configured photo.png was missing; GREEN media-green.log: 7/7; media-uri-red.log rejects unescaped manifest and recording URIs.
 * TDD proof (installed root): target/lomo/reports/manual/directory-layout/workspace-binding-red.log times out because the second workspace still reads the first root; data-green.log verifies the explicit installed-root input.
 * TDD proof (workspace scope): target/lomo/reports/manual/media-workspace-scope/red.log: a receipt published under workspace A was still served while workspace B was installed and A's manifest hints were offered to B's walk (2 failed / 7 passed); green.log: 9/9.
 * TDD proof (failure recovery): target/lomo/reports/manual/directory-selection/data-red.log:
 * Expected item but found Error(IOException); verification-green.log covers failure-as-state and recovery.
 * Test Change Justification:
 * Reason category: explicit inventory loading protocol.
 * Old behavior/assertion being replaced: raw map emissions carried no loading or failure state.
 * Why old assertion is no longer correct: unavailable provider observations must be explicit and recoverable.
 * Coverage preserved by: all existing entry/location assertions observe Ready entries; the new failure scenario
 * observes Loading, Unavailable and Ready on the same subscription without filtering failures.
 * Why this is not fitting the test to the implementation: the reported release crash requires a recoverable
 * failure result instead of a terminated application-scoped observer.
 * Excludes: physical device timing, Compose pixel styling and remote provider behavior.
 * Test Change Justification:
 * Reason category: user-selected media directories now govern memo-bound promotion.
 * Old behavior/assertion being replaced: finalized recordings always targeted media/ in the notes tree.
 * Why old assertion is no longer correct: the voice namespace must resolve through the selected voice grant.
 * Coverage preserved by: exact decoded capture URI, staged lease identity and final logical recording path.
 * Why this is not fitting the test to the implementation: the destination category follows the settings contract, not a private helper.

 * Reason category: regression coverage and platform fixture correction.
 * Old behavior/assertion being replaced: no existing result assertions are removed or weakened.
 * Why old assertion is no longer correct: All existing assertions are retained; the fixture additionally accepts a stateful configuration source to exercise directory switching and the engine-installed workspace as a StateFlow so workspace scoping can be exercised; its Direct root derives from that same workspace, mirroring production wiring.
 * Coverage preserved by: every existing scenario plus the explicit directory/query regressions.
 * Why this is not fitting the test to the implementation: expected results follow selected-directory identity and normalized-query behavior.
 */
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
                        activeMount = MutableStateFlow(imageMount(selection)),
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
                    val nested = MediaEntryId("media/photos/shared.png")
                    val unique = MediaEntryId("media/photos/unique.png")
                    val chosen = MediaEntryId("shared.png")
                    val nestedLocation = "content://provider/document/nested"
                    val uniqueLocation = "content://provider/document/unique"
                    val rootLocation = StorageLocation("content://provider/document/root")
                    val source = FakeFileDataSource().apply {
                        workspaceImageLocations[tree.raw] = mapOf(
                            nested.raw to nestedLocation,
                            unique.raw to uniqueLocation,
                        )
                    }
                    val repository = mediaEdgeRepository(
                        stage,
                        fileDataSource = source,
                        activeMount = MutableStateFlow(imageMount(tree)),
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
                    val source = FakeFileDataSource()
                    val mounted = MutableStateFlow(
                        imageMount(StorageLocation(workspace.path), image = "/selected-images"),
                    )
                    val committed = File(workspace, "images/a.png")
                    var scans = 0
                    val storage = object : com.lomo.data.source.MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) {
                            scans += 1
                        }
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        fileDataSource = source,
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
                        )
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
                    val source = FakeFileDataSource()
                    val repository = mediaEdgeRepository(workspace, fileDataSource = source, activeMount = mounted)
                    repository.readyImageLocations().test {
                        awaitItem() shouldBe emptyMap()
                        File(workspace, "images/old.png").apply {
                            requireNotNull(parentFile).mkdirs()
                            writeBytes(byteArrayOf(1, 2, 3))
                        }
                        val id = MediaEntryId("images/old.png")
                        repository.publishCommittedMedia(
                            listOf(MediaPromotePlan("old-receipt", stagedFacts("e".repeat(64)), id.raw)),
                        )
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
                    val source = FakeFileDataSource()
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/images"))
                    var unavailable = true
                    val storage = object : com.lomo.data.source.MediaStorageDataSource {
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
                        fileDataSource = source,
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
                    val source = FakeFileDataSource()
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/old"))
                    val entered = CompletableDeferred<Unit>()
                    val cancelled = CompletableDeferred<Unit>()
                    val oldListing = CompletableDeferred<List<Pair<String, String>>>()
                    val storage = object : com.lomo.data.source.MediaStorageDataSource {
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
                        fileDataSource = source,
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
                    val source = FakeFileDataSource()
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/images/first"))
                    var failure: java.io.IOException? = null
                    val storage = object : com.lomo.data.source.MediaStorageDataSource {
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
                        fileDataSource = source,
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
                    val source = FakeFileDataSource()
                    source.setRoot(StorageRootType.MAIN, first.raw)
                    source.workspaceImageLocations[first.raw] = mapOf(
                        "media/a.png" to "content://provider/document/first-a",
                    )
                    source.workspaceImageLocations[second.raw] = mapOf(
                        "media/b.png" to "content://provider/document/second-b",
                    )
                    val installed = MutableStateFlow(imageMount(first, image = first.raw))
                    val repository = mediaEdgeRepository(stage, fileDataSource = source, activeMount = installed)
                    repository.readyImageLocations().test {
                        awaitItem().keys shouldBe setOf(MediaEntryId("media/a.png"))
                        installed.value = imageMount(second, image = second.raw)
                        awaitItem().keys shouldBe setOf(MediaEntryId("media/b.png"))
                        source.getRootFlow(StorageRootType.MAIN).first() shouldBe first.raw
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

        test(
            "given a recording path containing URI syntax when allocated and finalized then its exact filesystem target survives",
        ) {
            val workspace = createTempDirectory(prefix = "lomo voice ").toFile()
            try {
                val file = File(workspace, "take #1.m4a").apply { writeBytes(byteArrayOf(1)) }
                val port = mockk<MediaPort>()
                val draft = DraftId("draft-uri")
                val staged = stagedFacts("a".repeat(64)).copy(
                    stagingPath = file.absolutePath,
                    mime = "audio/mp4",
                    humanNameHint = file.name,
                    suggestedFinalRelativePath = "media/take.m4a",
                )
                every { port.allocateRecordingTarget(workspace.absolutePath, "m4a") } returns file.absolutePath
                every { port.finalizeRecording(workspace.absolutePath, file.absolutePath, file.name) } returns staged
                every {
                    port.recordStageLease(
                        staged.copy(suggestedFinalRelativePath = "voice/take.m4a"),
                        MediaStageOwnerKind.Draft,
                        draft.value,
                    )
                } returns
                    MediaStageRecord(
                        "artifact-uri", staged.digest, staged.size, staged.mime, staged.stagingPath,
                        staged.humanNameHint, "voice/take.m4a",
                        listOf(MediaStageLease("artifact-uri", MediaStageOwnerKind.Draft, draft.value)), true,
                    )
                val repository = mediaEdgeRepository(workspace, mediaPort = port)
                val target = repository.allocateVoiceCaptureTarget(MediaEntryId(file.name))
                java.net.URI(target.raw).path shouldBe file.absolutePath
                repository.finalizeVoiceCapture(target, file.name, draft) shouldBe StorageLocation("voice/take.m4a")
            } finally {
                workspace.deleteRecursively()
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
                )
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
                    val source = FakeFileDataSource()
                    val root = StorageLocation(workspace.path)
                    val mounted = MutableStateFlow(imageMount(root, image = "/images/old"))
                    source.imageLocations["photo.png"] = "file:///images/old/photo.png"
                    val repository = mediaEdgeRepository(workspace, fileDataSource = source, activeMount = mounted)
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
            )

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
            )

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
            )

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
                )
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
                            workspaceConfigSource = FakeFileDataSource(),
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
            "given direct workspace without configured image directory when observing locations then nested media subtree populates inventory",
        ) {
            runTest {
                val workspace = createTempDirectory(prefix = "lomo-direct-inventory-").toFile()
                try {
                    val nested = File(workspace, "media/photos").apply { mkdirs() }
                    val nestedFile = File(nested, "pic.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                    val source = FakeFileDataSource().apply {
                        workspaceImageLocations[workspace.path] = mapOf(
                            "media/photos/pic.png" to nestedFile.toPath().toUri().toASCIIString(),
                        )
                    }
                    val storage = object : com.lomo.data.source.MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) = source.visitImageFiles(selection, visit)
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        fileDataSource = source,
                        mediaStorage = storage,
                        activeMount = MutableStateFlow(imageMount(StorageLocation(workspace.path), image = null)),
                    )

                    val entries = repository.readyImageLocations().first()
                    entries.keys shouldBe setOf(MediaEntryId("media/photos/pic.png"))
                    entries.getValue(MediaEntryId("media/photos/pic.png")).location.raw shouldBe
                        nestedFile.toPath().toUri().toASCIIString()
                } finally {
                    workspace.deleteRecursively()
                }
            }
        }

        test(
            "given direct workspace without configured image directory when nested media is deleted externally " +
                "then refreshImageLocations clears it",
        ) {
            runTest {
                val workspace = createTempDirectory(prefix = "lomo-direct-refresh-").toFile()
                try {
                    val nested = File(workspace, "media/photos").apply { mkdirs() }
                    val nestedFile = File(nested, "pic.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                    var inventory: Map<String, String> = mapOf(
                        "media/photos/pic.png" to nestedFile.toPath().toUri().toASCIIString(),
                    )
                    val storage = object : com.lomo.data.source.MediaStorageDataSource {
                        override suspend fun visitImageFiles(
                            selection: MediaStorageSelection,
                            visit: (String, String) -> Unit,
                        ) = inventory.forEach(visit)
                    }
                    val repository = mediaEdgeRepository(
                        workspace,
                        mediaStorage = storage,
                        activeMount = MutableStateFlow(imageMount(StorageLocation(workspace.path), image = null)),
                    )

                    repository.observeImageLocations().test {
                        awaitItem() shouldBe ImageLocationSnapshot.Loading
                        val initialReady = awaitItem().shouldBeInstanceOf<ImageLocationSnapshot.Ready>()
                        initialReady.observedEntries().keys shouldBe setOf(MediaEntryId("media/photos/pic.png"))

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
        fileDataSource: FakeFileDataSource = FakeFileDataSource(),
        activeMount: StateFlow<WorkspaceMount> = MutableStateFlow(imageMount(directRoot?.let(::StorageLocation))),
        mediaStorage: com.lomo.data.source.MediaStorageDataSource = fileDataSource,
        context: Context = mockk(),
    ): MediaEdgeRepository = MediaEdgeRepository(
        dependencies =
        MediaEdgeRepositoryDependencies(
            context = context,
            workspaceConfigSource = fileDataSource,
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
