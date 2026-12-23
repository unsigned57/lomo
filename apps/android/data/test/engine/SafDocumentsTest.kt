package com.lomo.data.engine

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import com.lomo.data.testing.documentProviderApi
import com.lomo.data.testing.fakes.MemoryDocumentProvider
import com.lomo.data.testing.fakes.completeDirectoryExtras
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.SyncReviewResolution
import com.lomo.domain.model.SyncReviewResolutionChoice
import com.lomo.domain.model.UnifiedSyncOperation
import com.lomo.domain.model.UnifiedSyncResult
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.SyncInboxPreferencesRepository
import com.lomo.domain.repository.SyncInboxRepository
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.SafDocCacheHandle
import com.lomo.nativebridge.StagedArtifactSource
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.koin.dsl.module
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.security.MessageDigest
import kotlin.io.path.createTempFile

class SafDocumentsTest : FunSpec() {
    init {
        documentProviderApi(Uri::class, DocumentsContract::class, ContentResolver::class)

        test("a single listing serves metadata for all siblings without permission to read their bodies") {
            val provider = MemoryDocumentProvider()
            val files = List(24) { provider.add("note-$it.md", MEMO) }
            provider.readBudget = 0
            provider.listingBudget = 1
            val documents = provider.connect()
            val items = documents.listChildren(TREE, WorkspaceTarget.Root, null, 32u).items
            items.map { it.documentId }.sorted() shouldBe files.map { it.id }.sorted()
            items.forEach { item ->
                item.digest shouldBe null
                val observed = documents.metadata(requireNotNull(item.displayName))
                observed?.documentId shouldBe item.documentId
                observed?.digest shouldBe null
            }
        }

        test("one content read returns the file with a digest of its exact bytes") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            provider.readBudget = 1
            val read = provider.connect().openRead(TREE, NAME)
            read.bytes shouldBe MEMO
            read.snapshot.documentId shouldBe file.id
            read.snapshot.digest shouldBe digest(MEMO)
        }

        test("a content snapshot can verify a note even when the provider only allows one read") {
            val provider = MemoryDocumentProvider()
            provider.add(NAME, MEMO)
            provider.readBudget = 1
            provider.connect().stat(TREE, WorkspaceTarget.Relative(NAME), SnapshotDigestMode.CONTENT)?.digest shouldBe
                digest(MEMO)
        }

        test("a listed handle reads the original bytes even when the parent can no longer be listed") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            provider.listingBudget = 0
            provider.readBudget = 1
            val result = provider.connect().readStream(TREE, "alias.md", file.id) { snapshot, input ->
                snapshot.target to input.readBytes()
            }
            result.first shouldBe WorkspaceTarget.Relative("alias.md")
            result.second shouldBe MEMO
        }

        test("a missing note reports its absence without opening any sibling") {
            val provider = MemoryDocumentProvider()
            provider.add("other.md", MEMO)
            provider.readBudget = 0
            shouldThrow<PlatformActionAccessException> {
                provider.connect().openRead(
                    TREE,
                    NAME,
                )
            }.code shouldBe "document_not_found"
        }

        test("a null metadata cursor cannot hide a note or authorize writing over it") {
            val provider = MemoryDocumentProvider()
            val original = provider.add(NAME, MEMO)
            val documents = provider.connect()
            documents.metadata(NAME)?.documentId shouldBe original.id
            provider.metadataAvailable = { false }
            shouldThrow<PlatformActionAccessException> {
                documents.metadata(NAME)
            }.code shouldBe "metadata_enumeration_incomplete"
            shouldThrow<PlatformActionAccessException> {
                documents.write(NAME, "replacement".encodeToByteArray(), WriteMode.REPLACE)
            }.code shouldBe "metadata_enumeration_incomplete"
            provider.metadataAvailable = { true }
            documents.openRead(TREE, NAME).bytes shouldBe MEMO
        }

        test("a missing file after a live listing is absent, including providers that throw for the old ID") {
            val provider = MemoryDocumentProvider()
            val original = provider.add(NAME, MEMO)
            val documents = provider.connect()
            documents.metadata(NAME)?.documentId shouldBe original.id
            provider.entries.remove(original.id)
            provider.metadataAvailable = { throw java.io.FileNotFoundException("removed") }
            documents.metadata(NAME) shouldBe null
        }

        test("a transient provider failure cannot turn a nonempty library into an empty one") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            val responses = listOf(null, loading(), completeDirectoryExtras).iterator()
            provider.listingExtras = { responses.next() }
            val page = provider.connect().listChildren(TREE, WorkspaceTarget.Root, null, 16u)
            page.items.single().documentId shouldBe file.id
        }

        test("retry exhaustion surfaces a loading or unreadable directory instead of a partial page") {
            val provider = MemoryDocumentProvider()
            provider.add(NAME)
            provider.listingBudget = 6
            val documents = provider.connect()
            provider.listingExtras = { null }
            shouldThrow<PlatformActionAccessException> {
                documents.listChildren(
                    TREE,
                    WorkspaceTarget.Root,
                    null,
                    16u,
                )
            }.code shouldBe "metadata_enumeration_incomplete"
            provider.listingExtras = { loading() }
            shouldThrow<PlatformActionAccessException> {
                documents.listChildren(
                    TREE,
                    WorkspaceTarget.Root,
                    null,
                    16u,
                )
            }.code shouldBe "metadata_enumeration_loading"
        }

        test("a fabricated page offset is rejected without scanning a directory") {
            val provider = MemoryDocumentProvider()
            provider.listingBudget = 0
            shouldThrow<PlatformActionAccessException> {
                provider.connect().listChildren(
                    TREE,
                    WorkspaceTarget.Root,
                    "1",
                    16u,
                )
            }.code shouldBe "invalid_page_cursor"
        }

        test("an empty child listing does not hide a note another app creates later") {
            val provider = MemoryDocumentProvider()
            val folder = provider.directory("day")
            val documents = provider.connect()
            documents.listChildren(TREE, WorkspaceTarget.Relative("day"), null, 16u).items shouldBe emptyList()
            documents.metadata("day/$NAME") shouldBe null
            val file = provider.add(NAME, MEMO, folder.id)
            documents.metadata("day/$NAME")?.documentId shouldBe file.id
        }

        test("a previous miss at the root expires as soon as the file appears") {
            val provider = MemoryDocumentProvider()
            provider.listingBudget = 2
            val documents = provider.connect()
            documents.metadata(NAME) shouldBe null
            val file = provider.add(NAME)
            documents.metadata(NAME)?.documentId shouldBe file.id
        }

        test("a provider acknowledgement cannot substitute for the actual persisted bytes") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            provider.output = { ByteArrayOutputStream() }
            provider.readBudget = 2
            shouldThrow<PlatformActionAccessException> {
                provider.connect().write(NAME, "new".encodeToByteArray(), WriteMode.REPLACE)
            }.code shouldBe "platform_postcondition_mismatch"
            file.bytes shouldBe MEMO
        }

        test("failure to open a new file removes the allocation and allows a new attempt") {
            val provider = MemoryDocumentProvider()
            val documents = provider.connect()
            val writable = provider.output
            provider.output = { null }
            shouldThrow<PlatformActionAccessException> { documents.write(NAME) }.code shouldBe "platform_io_error"
            provider.entries.isEmpty() shouldBe true
            provider.output = writable
            documents.write(NAME)
            provider.entries.values.single().bytes shouldBe MEMO
        }

        test("a provider may sanitize an allocated name if it can restore the exact requested name") {
            val provider = MemoryDocumentProvider()
            provider.create = { parent, mime, _ -> provider.add("sanitized", parent = parent, mime = mime) }
            val receipt = provider.connect().write(NAME)
            val file = provider.entries.values.single()
            file.name shouldBe NAME
            file.bytes shouldBe MEMO
            receipt.documentId shouldBe file.id
            receipt.digest shouldBe digest(MEMO)
            receipt.length shouldBe MEMO.size.toULong()
        }

        test("nameless or unrepairable allocations are never reported as completed files") {
            val provider = MemoryDocumentProvider()
            provider.rename = { _, _ -> null }
            for (name in listOf(null, "unrelated.md")) {
                provider.create = { parent, mime, _ -> provider.add(name, parent = parent, mime = mime) }
                shouldThrow<PlatformActionAccessException> {
                    provider.connect().write(
                        NAME,
                    )
                }.code shouldBe "platform_io_error"
                provider.entries.isEmpty() shouldBe true
            }
        }

        test("a name collision after a cached miss leaves the other writer's file intact") {
            val provider = MemoryDocumentProvider()
            val documents = provider.connect()
            documents.metadata(NAME) shouldBe null
            val other = "concurrent edit".encodeToByteArray()
            provider.create = { parent, mime, name ->
                provider.add(name, other, parent, mime)
                provider.add("provider-copy", parent = parent, mime = mime)
            }
            shouldThrow<PlatformActionAccessException> {
                documents.write(
                    NAME,
                )
            }.code shouldBe "platform_postcondition_mismatch"
            val retained = provider.entries.values.single()
            retained.name shouldBe NAME
            retained.bytes shouldBe other
        }

        test("a rename that returns a new ID with the wrong name still rolls back that allocation") {
            val provider = MemoryDocumentProvider()
            provider.create = { parent, mime, _ -> provider.add("sanitized", parent = parent, mime = mime) }
            provider.rename = { file, _ ->
                provider.entries.remove(file.id)
                provider.add("still-wrong.md", file.bytes, file.parent)
            }
            shouldThrow<PlatformActionAccessException> {
                provider.connect().write(
                    NAME,
                )
            }.code shouldBe "platform_io_error"
            provider.entries.isEmpty() shouldBe true
        }

        test("a file upload reports the bytes that can be read back") {
            val provider = MemoryDocumentProvider()
            val source = createTempFile("input", ".md").toFile()
            try {
                source.writeBytes(MEMO)
                val result = provider.connect().write(
                    TREE,
                    NAME,
                    source.declaredPayload(),
                    WriteMode.CREATE,
                    "text/markdown",
                ) { null }
                val receipt = result.shouldBeInstanceOf<WriteOutcome.Written>().snapshot
                receipt.digest shouldBe digest(MEMO)
                receipt.length shouldBe MEMO.size.toULong()
                provider.entries.getValue(receipt.documentId).bytes shouldBe MEMO
            } finally {
                source.delete()
            }
        }

        test("replayed or rejected uploads do not write again or accumulate open input files") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            val documents = provider.connect()
            provider.output = { error("unexpected upload") }
            val source = createTempFile("input", ".md").toFile()
            try {
                source.writeBytes(MEMO)
                val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.UnixOperatingSystemMXBean
                val before = os.openFileDescriptorCount
                val payload = source.declaredPayload()
                repeat(16) {
                    val replay = documents.write(TREE, NAME, payload, WriteMode.REPLACE, "text/markdown") { existing ->
                        val current = requireNotNull(existing)
                        current.digest shouldBe digest(MEMO)
                        ActionOutcome.AlreadySatisfied(PlatformActionOutput.WriteComplete(current.toMetadata()))
                    }
                    replay.shouldBeInstanceOf<WriteOutcome.Satisfied>()
                    shouldThrow<IllegalArgumentException> {
                        documents.write(TREE, NAME, payload, WriteMode.REPLACE, "text/markdown") {
                            throw IllegalArgumentException("declined")
                        }
                    }
                }
                // Allow unrelated JVM housekeeping, with no growth proportional to the number of files.
                (os.openFileDescriptorCount - before) shouldBeLessThan 4L
                file.bytes shouldBe MEMO
            } finally {
                source.delete()
            }
        }

        test("directory creation and a same-directory rename work without reading note bodies") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            provider.readBudget = 0
            val documents = provider.connect()
            val directory = documents.ensureDirectory(TREE, "day")
            directory.kind shouldBe DocumentKind.DIRECTORY
            documents.ensureDirectory(TREE, "day").documentId shouldBe directory.documentId
            val moved = documents.move(TREE, NAME, "renamed.md")
            moved.digest shouldBe null
            moved.displayName shouldBe "renamed.md"
            provider.entries.getValue(moved.documentId).bytes shouldBe MEMO
            file.name shouldBe "renamed.md"
            documents.metadata(NAME) shouldBe null
        }

        test("a cross-folder move keeps the bytes and only exposes them at the destination") {
            val provider = MemoryDocumentProvider()
            provider.add(NAME, MEMO)
            val documents = provider.connect()
            documents.move(TREE, NAME, "day/renamed.md")
            documents.metadata(NAME) shouldBe null
            documents.openRead(TREE, "day/renamed.md").bytes shouldBe MEMO
        }

        test("a nested file can be created within a listing budget of one per directory") {
            val provider = MemoryDocumentProvider()
            val folder = provider.directory("day")
            provider.listingBudget = 2
            val documents = provider.connect()
            documents.ensureDirectory(TREE, "day")
            val receipt = documents.write("day/$NAME")
            val file = provider.entries.getValue(receipt.documentId)
            file.parent shouldBe folder.id
            file.bytes shouldBe MEMO
            documents.metadata("day/$NAME")?.documentId shouldBe file.id
        }

        test("a renamed or deleted parent never receives a child meant for its former path") {
            val provider = MemoryDocumentProvider()
            val documents = provider.connect()
            val first = provider.directory("day")
            documents.ensureDirectory(TREE, "day")
            first.name = "elsewhere"
            val second = provider.directory("day")
            val created = documents.write("day/$NAME")
            provider.entries.getValue(created.documentId).parent shouldBe second.id

            provider.entries.remove(second.id)
            provider.create = { _, _, _ -> throw IOException("unavailable") }
            shouldThrow<IOException> { documents.write("day/new.md") }
            provider.entries.values.none { it.parent == first.id || it.name == "new.md" } shouldBe true
        }

        test("a hundred new files do not require repeated enumeration of an expanding folder") {
            val provider = MemoryDocumentProvider()
            provider.listingBudget = 1
            val documents = provider.connect()
            repeat(100) { index ->
                val name = "note-$index.md"
                val receipt = documents.write(name)
                receipt.displayName shouldBe name
                provider.entries.getValue(receipt.documentId).bytes shouldBe MEMO
            }
            provider.entries.size shouldBe 100
        }

        test("replacements see the last committed bytes even with no remaining sibling queries") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            val documents = provider.connect()
            documents.metadata(NAME)?.documentId shouldBe file.id
            provider.listingBudget = 0
            repeat(32) { index ->
                val bytes = "edition-$index".encodeToByteArray()
                val previous = digest(file.bytes)
                val result = documents.write(NAME, bytes, WriteMode.REPLACE) { current ->
                    requireNotNull(current).digest shouldBe previous
                    null
                }
                result.digest shouldBe digest(bytes)
                file.bytes shouldBe bytes
            }
        }

        test("a replacement cannot use the previous occupant after an external rename") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            val documents = provider.connect()
            documents.metadata(NAME)?.documentId shouldBe file.id
            file.name = "elsewhere.md"
            shouldThrow<IOException> {
                documents.write(NAME, "new".encodeToByteArray(), WriteMode.REPLACE) { current ->
                    current shouldBe null
                    throw IOException("no previous version")
                }
            }
            file.bytes shouldBe MEMO
        }

        test("renaming a file and reusing its old name does not expose the renamed bytes") {
            val provider = MemoryDocumentProvider()
            val file = provider.add(NAME, MEMO)
            val documents = provider.connect()
            documents.metadata(NAME)?.documentId shouldBe file.id
            file.name = "private.md"
            val fresh = provider.add(NAME, "replacement".encodeToByteArray())
            provider.readBudget = 1
            documents.openRead(TREE, NAME).bytes shouldBe fresh.bytes
        }

        test("the same name and ID under a renamed ancestor do not authorize reading the original file") {
            val provider = MemoryDocumentProvider()
            val old = provider.directory("day")
            val initial = provider.add(NAME, MEMO, old.id)
            val documents = provider.connect()
            documents.metadata("day/$NAME")?.documentId shouldBe initial.id
            old.name = "moved"
            val current = provider.directory("day")
            val replacement = provider.add(NAME, "fresh".encodeToByteArray(), current.id)
            documents.metadata("day/$NAME")?.documentId shouldBe replacement.id
            documents.listChildren(TREE, WorkspaceTarget.Relative("day"), null, 10u).items.single()
                .documentId shouldBe replacement.id
        }

        test("a nested Markdown drop in a granted inbox must be reapproved after a same-size replacement") {
            val provider = MemoryDocumentProvider()
            val folder = provider.directory("memo")
            val original = provider.add("from-phone.md", "alpha".toByteArray(), folder.id)
            workspaceTest(module { single<PlatformDocumentsGateway> { provider.connect() } }) { root ->
                openLibrary(root.resolve("library"))
                get<DirectorySettingsRepository>().applyLocation(
                    StorageAreaUpdate(StorageArea.SYNC_INBOX, StorageLocation(provider.grant)),
                )
                get<SyncInboxPreferencesRepository>().setSyncInboxEnabled(true)
                val inbox = get<SyncInboxRepository>()
                suspend fun preview() = inbox.sync(UnifiedSyncOperation.MANUAL_SYNC)
                    .shouldBeInstanceOf<UnifiedSyncResult.Review>().review

                val previous = preview()
                previous.items.single().incomingContent shouldBe "alpha"
                val choice = SyncReviewResolution(
                    mapOf(previous.items.single().relativePath to SyncReviewResolutionChoice.KEEP_INCOMING),
                )
                original.bytes = "bravo".toByteArray()
                inbox.resolveReview(choice, previous).shouldBeInstanceOf<UnifiedSyncResult.Error>()
                get<MemoQueryRepository>().getRecentMemos(5) shouldBe emptyList()
                provider.entries.getValue(original.id).bytes shouldBe "bravo".toByteArray()
                val current = preview()
                current.items.single().incomingContent shouldBe "bravo"
                inbox.resolveReview(choice, current).shouldBeInstanceOf<UnifiedSyncResult.Success>()
                get<MemoQueryRepository>().getRecentMemos(5).single().content shouldBe "bravo"
                provider.entries.containsKey(original.id) shouldBe false
            }
        }

        test("cached handles survive a restart but must follow a replacement at the same path") {
            workspaceTest { root ->
                fun cache() = NativeSafDocumentHandleStore(SafDocCacheHandle.open(root.absolutePath))

                val provider = MemoryDocumentProvider()
                val file = provider.add(NAME, MEMO)
                val folder = provider.directory("day")
                cache().use {
                    provider.connect(it).listChildren(TREE, WorkspaceTarget.Root, null, 16u).items.size shouldBe 2
                }
                cache().use {
                    provider.listingBudget = 0
                    val reopened = provider.connect(it)
                    reopened.metadata(NAME)?.documentId shouldBe file.id
                    reopened.ensureDirectory(TREE, "day").documentId shouldBe folder.id
                }
                provider.entries.remove(file.id)
                val replacement = provider.add(NAME)
                provider.listingBudget = 1
                cache().use { provider.connect(it).metadata(NAME)?.documentId shouldBe replacement.id }
                provider.listingBudget = 0
                cache().use { provider.connect(it).metadata(NAME)?.documentId shouldBe replacement.id }
            }
        }

        test("deleting by an old path cannot delete a document moved to a different folder") {
            val provider = MemoryDocumentProvider()
            val initial = provider.directory("day")
            val moved = provider.add(NAME, MEMO, initial.id)
            val documents = provider.connect()
            documents.listChildren(TREE, WorkspaceTarget.Relative("day"), null, 10u)
                .items.single().documentId shouldBe moved.id
            moved.parent = provider.directory("other").id
            documents.delete(TREE, "day/$NAME")
            provider.entries.getValue(moved.id).bytes shouldBe MEMO
            documents.metadata("day/$NAME") shouldBe null
        }

        test("moving a directory elsewhere cannot redirect a query for its replacement") {
            val provider = MemoryDocumentProvider()
            val old = provider.directory("day")
            val documents = provider.connect()
            documents.listChildren(TREE, WorkspaceTarget.Root, null, 10u)
            old.parent = provider.directory("other").id
            val replacement = provider.directory("day")
            val current = provider.add(NAME, MEMO, replacement.id)
            documents.metadata("day/$NAME")?.documentId shouldBe current.id
        }

        test("providers without path lookup can still replace an opaque handle") {
            val provider = MemoryDocumentProvider()
            val original = provider.add(NAME)
            val documents = provider.connect()
            documents.listChildren(TREE, WorkspaceTarget.Root, null, 10u)
            provider.supportsPaths = false
            original.parent = provider.directory("other").id
            val replacement = provider.add(NAME)
            documents.metadata(NAME)?.documentId shouldBe replacement.id
        }

        test("a cross-user grant opens the selected profile but uses provider-local document URIs") {
            val provider = MemoryDocumentProvider()
            val raw = TREE.replace("://", "://0@")
            val selected = mockk<Uri>()
            val resolver = mockk<ContentResolver>()
            val client = mockk<ContentProviderClient>()
            var closed = false
            every { Uri.parse(raw) } returns selected
            every { resolver.acquireContentProviderClient(selected) } returns client
            every { ContentResolver.wrap(client) } returns provider.resolver
            every { client.close() } answers { closed = true }
            val documents = ContentResolverPlatformDocumentsGateway(
                resolver,
                providerConnector = object : SafProviderConnector {
                    override fun <T> connect(
                        resolver: ContentResolver,
                        tree: Uri,
                        operation: (ContentResolver) -> T,
                    ): T = withDocumentProviderConnection(resolver, tree, operation)
                },
            )
            val folder = documents.ensureDirectory(raw, "day")
            folder.kind shouldBe DocumentKind.DIRECTORY
            provider.entries.getValue(folder.documentId).name shouldBe "day"
            closed shouldBe true
        }

        test("an external document preserves the selected profile even for an escaped authority") {
            val tree = mockk<Uri>()
            val built = mockk<Uri>()
            val builder = mockk<Uri.Builder>()
            val external = mockk<Uri>()
            every { DocumentsContract.buildDocumentUriUsingTree(tree, "note") } returns built
            every { built.buildUpon() } returns builder
            every { builder.encodedAuthority("0@com.lomo.documents") } returns builder
            every { builder.build() } returns external

            buildTreeDocumentUri("content://0%40com.lomo.documents/tree/root", tree, "note") shouldBe external
            buildTreeDocumentUri(TREE, tree, "note") shouldBe built
        }
    }
}

private const val TREE = "content://com.lomo.documents/tree/root"
private const val NAME = "2026_08_06.md"
private val MEMO = "# memo\n\nbody".encodeToByteArray()

private fun MemoryDocumentProvider.connect(
    handles: SafDocumentHandleStore = BindableSafDocumentHandleStore(),
): PlatformDocumentsGateway = ContentResolverPlatformDocumentsGateway(
    resolver,
    transientRetryDelaysMillis = longArrayOf(0, 0),
    handleStore = handles,
)

private fun PlatformDocumentsGateway.metadata(path: String) =
    stat(TREE, WorkspaceTarget.Relative(path), SnapshotDigestMode.METADATA_ONLY)

private fun PlatformDocumentsGateway.write(
    name: String,
    bytes: ByteArray = MEMO,
    mode: WriteMode = WriteMode.CREATE,
    arbitration: WriteArbitration = { null },
): PlatformDocumentSnapshot {
    val source = createTempFile("note", ".md").toFile()
    try {
        source.writeBytes(bytes)
        return write(TREE, name, source.declaredPayload(), mode, "text/markdown", arbitration)
            .shouldBeInstanceOf<WriteOutcome.Written>().snapshot
    } finally {
        source.delete()
    }
}

internal fun File.declaredPayload(): DocumentPayload = ExchangeResolver(requireNotNull(parentFile)).stagedSource(
    StagedArtifactSource(absolutePath, length().toULong(), digest(readBytes())),
)

private fun loading(): Bundle = mockk {
    every { getBoolean(DocumentsContract.EXTRA_LOADING) } returns true
    every { containsKey(DocumentsContract.EXTRA_ERROR) } returns false
}

private fun digest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
