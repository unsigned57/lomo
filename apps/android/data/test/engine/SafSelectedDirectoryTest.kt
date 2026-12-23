package com.lomo.data.engine

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.lomo.data.testing.documentProviderApi
import com.lomo.data.testing.fakes.FakeCursor
import com.lomo.nativebridge.WorkspaceTarget
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

class SafSelectedDirectoryTest :
    FunSpec({
        documentProviderApi(Uri::class, DocumentsContract::class)
        test("given a selected child document when observing root then the parent tree is never substituted") {
            with(SafSelectedDirectoryFixture()) {
                gateway.stat(
                    raw,
                    WorkspaceTarget.Root,
                    SnapshotDigestMode.METADATA_ONLY,
                )?.documentId shouldBe "parent/images"
                gateway.listChildren(
                    raw,
                    WorkspaceTarget.Root,
                    null,
                    64u,
                ).items.map { it.displayName } shouldBe listOf("inside.png")
            }
        }
        test(
            "given a selected directory document when identifying the capability then its own document id is canonical",
        ) {
            SafWorkspaceIdentity.fromTreeUri("content://provider/tree/parent/document/parent%2Fimages") shouldBe
                SafWorkspaceIdentity.fromTreeUri("content://provider/tree/parent%2Fimages")
        }
    })

private class SafSelectedDirectoryFixture {
    val raw = "content://provider/tree/parent/document/parent%2Fimages"
    val gateway: ContentResolverPlatformDocumentsGateway

    init {
        val root = mockk<Uri>()
        val parent = mockk<Uri>()
        val child = mockk<Uri>()
        val resolver = mockk<ContentResolver>()
        val selectedChildren = mockk<Uri>()
        val parentChildren = mockk<Uri>()
        val imageUri = mockk<Uri>()
        every { Uri.parse(raw) } returns root
        every { DocumentsContract.getTreeDocumentId(root) } returns "parent"
        every { DocumentsContract.getDocumentId(root) } returns "parent/images"
        every { DocumentsContract.buildDocumentUriUsingTree(root, "parent") } returns parent
        every { DocumentsContract.buildDocumentUriUsingTree(root, "parent/images") } returns child
        every { DocumentsContract.buildChildDocumentsUriUsingTree(root, "parent/images") } returns selectedChildren
        every { DocumentsContract.buildChildDocumentsUriUsingTree(root, "parent") } returns parentChildren
        every { DocumentsContract.buildDocumentUriUsingTree(root, "parent/images/inside.png") } returns imageUri
        every { resolver.query(any<Uri>(), any<Array<String>>(), null, null, null) } answers {
            val row = when (firstArg<Uri>()) {
                selectedChildren -> listOf("parent/images/inside.png", "inside.png", "image/png", 3L, 1L)
                parentChildren -> listOf("parent/outside.png", "outside.png", "image/png", 3L, 1L)
                child -> listOf("parent/images", "images", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 1L)
                else -> listOf("parent", "notes", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 1L)
            }
            FakeCursor(ContentResolverPlatformDocumentsGateway.DOCUMENT_PROJECTION, listOf(row))
        }
        gateway = ContentResolverPlatformDocumentsGateway(resolver)
    }
}
