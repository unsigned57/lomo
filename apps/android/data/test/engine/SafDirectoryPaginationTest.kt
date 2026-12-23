package com.lomo.data.engine

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import com.lomo.data.testing.documentProviderApi
import com.lomo.data.testing.fakes.FakeCursor
import com.lomo.data.testing.workspaceTest
import com.lomo.nativebridge.SafDocCacheHandle
import com.lomo.nativebridge.WorkspaceTarget
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk

class SafDirectoryPaginationTest : FunSpec() {
    init {
        documentProviderApi(Uri::class, DocumentsContract::class)

        test("given 4097 siblings when paging across external additions then one snapshot emits each original once") {
            val fixture = DirectoryProvider(4097)
            val first = fixture.page()
            fixture.names = listOf("!external.md") + fixture.names.reversed()
            val names = first.items.map { it.displayName }.toMutableList()
            var cursor = first.nextCursor
            while (cursor != null) {
                val page = fixture.page(cursor)
                names += page.items.map { it.displayName }
                cursor = page.nextCursor
            }
            names shouldBe (0 until 4097).map { "$it.md" }.sorted()
            fixture.queries shouldBe 1
            val fresh = fixture.page()
            fresh.items.first().displayName shouldBe "!external.md"
            fixture.queries shouldBe 2
        }

        test("given a foreign directory cursor when resumed then no unrelated provider query occurs") {
            val fixture = DirectoryProvider(513)
            val cursor = requireNotNull(fixture.page().nextCursor)
            val failure = shouldThrow<PlatformActionAccessException> {
                fixture.gateway.listChildren(TREE, WorkspaceTarget.Relative("other"), cursor, 512u)
            }
            failure.code shouldBe "invalid_page_cursor"
            fixture.queries shouldBe 1
        }

        test("given malformed cursors when resumed then offsets never silently restart enumeration") {
            val fixture = DirectoryProvider(3)
            for (cursor in listOf("1", "garbage", "-1", "s1.missing.512")) {
                val failure = shouldThrow<PlatformActionAccessException> { fixture.page(cursor) }
                failure.code shouldBe "invalid_page_cursor"
            }
            fixture.queries shouldBe 0
        }

        test("given a finished snapshot when resumed then released evidence is explicitly stale") {
            val fixture = DirectoryProvider(513)
            val cursor = requireNotNull(fixture.page().nextCursor)
            fixture.page(cursor).items.size shouldBe 1
            val failure = shouldThrow<PlatformActionAccessException> { fixture.page(cursor) }
            failure.code shouldBe "stale_directory_cursor"
            fixture.queries shouldBe 1
        }

        test("given 2600 siblings when paged through gateway spool dir then all rows return once and spool cleans up") {
            val spoolDir = kotlin.io.path.createTempDirectory("gateway-spool-test").toFile()
            try {
                val fixture = DirectoryProvider(2_600, spoolDir = spoolDir)
                val first = fixture.page()
                val names = first.items.map { it.displayName }.toMutableList()
                var cursor = first.nextCursor
                while (cursor != null) {
                    val page = fixture.page(cursor)
                    names += page.items.map { it.displayName }
                    cursor = page.nextCursor
                }
                names shouldBe (0 until 2_600).map { "$it.md" }.sorted()
                fixture.queries shouldBe 1
                spoolDir.listFiles().orEmpty().shouldBeEmpty()
            } finally {
                spoolDir.deleteRecursively()
            }
        }

        test("a listing larger than 8 MiB keeps every page and durable handles after reopening") {
            workspaceTest { root ->
                val count = 2_300
                val longSuffix = "x".repeat(1_800)
                val rows = (0 until count).map { i ->
                    listOf("doc-$i-$longSuffix", "f-$i.md", "text/markdown", (1_000L + i), (2_000L + i))
                }
                val resolver = mockk<ContentResolver>()
                val tree = mockk<Uri>()
                val children = mockk<Uri>()
                every { Uri.parse(TREE) } returns tree
                every { DocumentsContract.getTreeDocumentId(tree) } returns "root"
                every { DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root") } returns children
                every { resolver.query(children, any<Array<String>>(), null, null, null) } answers {
                    FakeCursor(ContentResolverPlatformDocumentsGateway.DOCUMENT_PROJECTION, rows)
                }
                fun openHandles() = NativeSafDocumentHandleStore(SafDocCacheHandle.open(root.absolutePath))

                openHandles().use { store ->
                    val spoolDir = root.resolve("spool").apply { mkdirs() }
                    val gateway = ContentResolverPlatformDocumentsGateway(
                        contentResolver = resolver,
                        spoolDir = spoolDir,
                        handleStore = store,
                    )
                    val first = gateway.listChildren(TREE, WorkspaceTarget.Root, null, 512u)
                    val observedNames = first.items.map { it.displayName }.toMutableList()
                    var cursor = first.nextCursor
                    while (cursor != null) {
                        val page = gateway.listChildren(TREE, WorkspaceTarget.Root, cursor, 512u)
                        observedNames += page.items.map { it.displayName }
                        cursor = page.nextCursor
                    }
                    observedNames shouldBe (0 until count).map { "f-$it.md" }.sorted()
                    requireNotNull(spoolDir.listFiles()).shouldBeEmpty()
                }
                openHandles().use { store ->
                    for (index in listOf(0, 42, 512, count - 1)) {
                        val name = "f-$index.md"
                        store.get(TREE, "root", name) shouldBe SafCachedChild(
                            displayName = name,
                            documentId = "doc-$index-$longSuffix",
                            relativePath = name,
                            sizeBytes = 1_000L + index,
                            lastModifiedMs = 2_000L + index,
                        )
                    }
                }
            }
        }
    }
}

private class DirectoryProvider(count: Int, spoolDir: java.io.File? = null) {
    private val resolver = mockk<ContentResolver>()
    private val tree = mockk<Uri>()
    private val children = mockk<Uri>()
    val gateway = ContentResolverPlatformDocumentsGateway(resolver, spoolDir = spoolDir)
    var names = (0 until count).map { "$it.md" }
    var queries = 0

    init {
        every { Uri.parse(TREE) } returns tree
        every { DocumentsContract.getTreeDocumentId(tree) } returns "root"
        every { DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root") } returns children
        every { resolver.query(children, any<Array<String>>(), null, null, null) } answers {
            queries += 1
            metadataCursor(names.toList())
        }
    }

    fun page(cursor: String? = null) = gateway.listChildren(TREE, WorkspaceTarget.Root, cursor, 512u)
}

private fun metadataCursor(names: List<String>): Cursor = FakeCursor(
    ContentResolverPlatformDocumentsGateway.DOCUMENT_PROJECTION,
    names.map { name -> listOf("root/$name", name, "text/markdown", 128L, 128L) },
)

private const val TREE = "content://com.lomo.documents/tree/root"
