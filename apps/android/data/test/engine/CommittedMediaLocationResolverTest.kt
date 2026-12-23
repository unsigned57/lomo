package com.lomo.data.engine

import android.net.Uri
import android.provider.DocumentsContract
import com.lomo.data.testing.documentProviderApi
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceMount
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlin.io.path.createTempDirectory

class CommittedMediaLocationResolverTest : FunSpec() {
    private fun yearlyMount(path: String): WorkspaceMount {
        val root = StorageLocation(path)
        return WorkspaceMount.Opening.copy(
            location = root,
            attachments = com.lomo.domain.model.WorkspaceAttachmentDirectories(root, root, yearly = true),
        )
    }

    init {
        documentProviderApi(Uri::class, DocumentsContract::class)

        test(
            "given a Direct path containing spaces and hash when resolved then its URI preserves the exact file identity",
        ) {
            val root = createTempDirectory(prefix = "lomo media ").toFile()
            try {
                val file = File(root, "2026/media/photo #1.png").apply {
                    requireNotNull(parentFile).mkdirs()
                    writeBytes(byteArrayOf(1))
                }
                val resolver = CommittedMediaLocationResolver(
                    { yearlyMount(root.absolutePath) },
                    mockk(),
                )
                val raw = requireNotNull(resolver.resolve("2026/media/photo #1.png")).raw
                java.net.URI(raw).path shouldBe file.absolutePath
                java.net.URI(raw).fragment shouldBe null
            } finally {
                root.deleteRecursively()
            }
        }

        test("given opaque SAF document identity when committed media resolves then the observed URI is returned") {
            val tree = "content://provider/tree/root"
            val location = "content://provider/tree/root/document/opaque-42"
            val treeUri = mockk<Uri>()
            val finalUri = mockk<Uri>()
            every { Uri.parse(tree) } returns treeUri
            every { DocumentsContract.buildDocumentUriUsingTree(treeUri, "opaque-42") } returns finalUri
            every { finalUri.toString() } returns location
            val gateway = mockk<PlatformDocumentsGateway>()
            every {
                gateway.stat(
                    tree,
                    WorkspaceTarget.Relative("2026/media/photo.png"),
                    SnapshotDigestMode.METADATA_ONLY,
                )
            } returns
                PlatformDocumentSnapshot(
                    target = WorkspaceTarget.Relative("2026/media/photo.png"),
                    kind = DocumentKind.FILE,
                    mimeType = "image/png",
                    length = 10uL,
                    lastModifiedEpochMillis = 1L,
                    documentId = "opaque-42",
                    digest = null,
                )

            CommittedMediaLocationResolver(
                { yearlyMount(tree) },
                gateway,
            ).resolve("2026/media/photo.png") shouldBe
                StorageLocation(location)
        }

        test("given missing SAF media when its committed path resolves then no URI is fabricated") {
            val tree = "content://provider/tree/root"
            val gateway = mockk<PlatformDocumentsGateway>()
            every {
                gateway.stat(
                    tree,
                    WorkspaceTarget.Relative("2026/media/missing.png"),
                    SnapshotDigestMode.METADATA_ONLY,
                )
            } returns null

            CommittedMediaLocationResolver(
                { yearlyMount(tree) },
                gateway,
            ).resolve("2026/media/missing.png") shouldBe null
        }
    }
}
