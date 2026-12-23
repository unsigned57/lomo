package com.lomo.data.source

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.lomo.data.engine.ContentResolverPlatformDocumentsGateway
import com.lomo.data.engine.PlatformDocumentSnapshot
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.PlatformMetadataPage
import com.lomo.data.testing.documentProviderApi
import com.lomo.data.testing.fakes.FakeAttachmentNameClassifier
import com.lomo.data.testing.fakes.FakeCursor
import com.lomo.domain.model.MediaClass
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest

class SelectedMediaDirectoryScanTest :
    FunSpec({
        documentProviderApi(Uri::class, DocumentsContract::class, DocumentFile::class)
        test("given a selected SAF child when scanning then the parent grant cannot supply images") {
            runTest {
                with(SelectedMediaDirectoryFixture()) {
                    val gateway = ContentResolverPlatformDocumentsGateway(context.contentResolver)
                    MediaStorageSelection(null, raw).images(documents = gateway) shouldBe
                        listOf("images/inside.png" to inside.toString())
                    MediaStorageSelection(raw, raw).images(documents = gateway) shouldBe
                        listOf("inside.png" to inside.toString())
                    MediaStorageSelection(raw, null).images(documents = mockk()) shouldBe emptyList()
                    val player = com.lomo.data.media.WorkspaceMediaResolver(
                        { com.lomo.data.media.audioMount(null, raw) },
                        gateway,
                    )
                    player.resolve("voice/inside.png", MediaClass.AUDIO) shouldBe inside.toString()
                    player.resolve("voice/outside.png", MediaClass.AUDIO) shouldBe null
                }
            }
        }
        test("given one full listing page of mixed media when scanning then one call classifies it in order") {
            runTest {
                val names =
                    List(256) { index ->
                        when (index % 4) {
                            0 -> "图片-$index.png"
                            1 -> "voice-$index.m4a"
                            2 -> "clip-$index.mp4"
                            else -> "note-$index.txt"
                        }
                    }
                with(SelectedMediaDirectoryFixture(names)) {
                    val classifier = FakeAttachmentNameClassifier()
                    val images = MediaStorageSelection(raw, raw).images(
                        classifier,
                        ContentResolverPlatformDocumentsGateway(context.contentResolver),
                    )
                    classifier.batches.size shouldBe 1
                    images.map { it.first }.toSet() shouldBe names.filter { it.endsWith(".png") }.toSet()
                }
            }
        }
        test("given an empty selected directory when scanning then no name is classified") {
            runTest {
                with(SelectedMediaDirectoryFixture(emptyList())) {
                    val classifier = FakeAttachmentNameClassifier()
                    MediaStorageSelection(raw, raw).images(
                        classifier,
                        ContentResolverPlatformDocumentsGateway(context.contentResolver),
                    ) shouldBe emptyList()
                    classifier.batches shouldBe emptyList()
                }
            }
        }

        test("yearly scan only descends into year media directories") {
            runTest {
                with(SelectedMediaDirectoryFixture()) {
                    val gateway = mockk<PlatformDocumentsGateway>()
                    val media = imageScanDocument("2026", DocumentKind.DIRECTORY)
                    val nested = imageScanDocument("2026/media", DocumentKind.DIRECTORY)
                    val image = imageScanDocument("2026/media/inside.png", DocumentKind.FILE)
                    every { gateway.withReadBatch<Unit>(raw, any()) } answers {
                        secondArg<(PlatformDocumentsGateway) -> Unit>()(gateway)
                    }
                    every { gateway.listChildren(raw, WorkspaceTarget.Root, null, 256u) } returns
                        PlatformMetadataPage(listOf(media, imageScanDocument("images", DocumentKind.DIRECTORY)), null)
                    every { gateway.listChildren(raw, media.target, null, 256u) } returns
                        PlatformMetadataPage(listOf(nested), null)
                    every { gateway.listChildren(raw, nested.target, null, 256u) } returns
                        PlatformMetadataPage(listOf(image), null)
                    MediaStorageSelection(raw, raw, yearly = true).images(documents = gateway) shouldBe
                        listOf("2026/media/inside.png" to inside.toString())
                }
            }
        }
    })

private fun imageScanDocument(path: String, kind: DocumentKind) = PlatformDocumentSnapshot(
    target = WorkspaceTarget.Relative(path),
    kind = kind,
    mimeType = null,
    length = 3uL,
    lastModifiedEpochMillis = 1L,
    documentId = "opaque-${path.substringAfterLast('/')}",
    digest = null,
)

private class SelectedMediaDirectoryFixture(childNames: List<String> = listOf("inside.png")) {
    val raw = "content://provider/tree/parent/document/parent%2Fimages"
    val selected = mockk<Uri>()
    val inside = mockk<Uri>()
    val context = mockk<Context>()

    init {
        val outside = mockk<Uri>()
        val children = mockk<Uri>()
        val resolver = mockk<ContentResolver>()
        val parent = mockk<DocumentFile>()
        val unrelated = mockk<DocumentFile>()
        every { selected.toString() } returns raw
        every { Uri.parse(raw) } returns selected
        every { inside.toString() } returns "content://provider/tree/parent/document/opaque-image"
        every { outside.toString() } returns "content://provider/tree/parent/document/outside"
        every { context.contentResolver } returns resolver
        every { DocumentsContract.getDocumentId(selected) } returns "parent/images"
        every { DocumentsContract.getTreeDocumentId(selected) } returns "parent"
        every { DocumentsContract.buildChildDocumentsUriUsingTree(selected, "parent/images") } returns children
        every { DocumentsContract.buildDocumentUriUsingTree(selected, any()) } returns inside
        val insidePath = mockk<DocumentsContract.Path> {
            every { path } returns listOf("parent/images", "opaque-image")
        }
        every { DocumentsContract.findDocumentPath(resolver, inside) } returns insidePath
        every { resolver.query(children, any<Array<String>>(), null, null, null) } answers {
            FakeCursor(
                ContentResolverPlatformDocumentsGateway.DOCUMENT_PROJECTION,
                childNames.map { name -> listOf("opaque-image", name, "application/octet-stream", 3L, 1L) },
            )
        }
        every { resolver.query(inside, any<Array<String>>(), null, null, null) } answers {
            FakeCursor(
                ContentResolverPlatformDocumentsGateway.DOCUMENT_PROJECTION,
                listOf(
                    listOf("opaque-image", "inside.png", "image/png", 3L, 1L),
                ),
            )
        }
        // AndroidX fromTreeUri re-roots at the grant. This models the original wrong lane.
        every { DocumentFile.fromTreeUri(context, selected) } returns parent
        every { parent.listFiles() } returns arrayOf(unrelated)
        every { unrelated.name } returns "outside.png"
        every { unrelated.isFile } returns true
        every { unrelated.uri } returns outside
        every { parent.findFile("inside.png") } returns null
        every { parent.findFile("outside.png") } returns unrelated
    }
}
