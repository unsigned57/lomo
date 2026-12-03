/*
 * Behavior Contract:
 * Capability: bounded lifetime and disk-spooled large pagination for SAF directory observations;
 * owner: data; priority: P1.
 * Scenarios:
 * - Given sixteen unfinished listings, when another starts, then the oldest cursor becomes
 *   explicitly stale (cleaning up any spool dir) and the newest completes accurately.
 * - Given more than 2,048 rows (and >32 MiB of metadata), when captured via streaming begin, then
 *   rows spool to 512-row disk chunk files without resource_limit failure, resume in exact order,
 *   and remove all spool files upon completion or eviction.
 * - Given a valid snapshot but an out-of-range bound or page size, when resumed, then the
 *   boundary rejects it without consuming the valid continuation.
 * Observable outcomes: exact returned rows, classified cursor failures, and spool dir cleanup.
 * Test Change Justification:
 * - Reason category: removed arbitrary 32 MiB snapshot cap via bounded chunked disk spooling.
 * - Old behavior/assertion being replaced: single-shot capture rejected >32 MiB with
 *   directory_snapshot_too_large.
 * - Why old assertion is no longer correct: Plan §6.1 removes the hard snapshot byte cliff by
 *   spooling directories >2,048 rows to 512-row chunk files under spoolDir.
 * - Coverage preserved by: 16-snapshot LRU staleness, cursor/page-size rejection, plus new
 *   >2,048-row / >32 MiB disk-spooled resume and deterministic spool-cleanup assertions.
 * - Why this is not fitting the test to the implementation: tests the observable streaming
 *   scalability and resource-reclamation contract directly.
 */
package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.io.path.createTempDirectory

class SafDirectoryPagesTest : DataFunSpec() {
    init {
        test(
            "given sixteen pending listings when a seventeenth begins then the oldest is stale and the newest completes",
        ) {
            val pages = SafDirectoryPages()
            val rows = (0..512).map(::snapshot)
            val old = requireNotNull(pages.first("tree", WorkspaceTarget.Root, rows, 512u).nextCursor)
            var latest = old
            repeat(16) {
                latest = requireNotNull(pages.first("tree", WorkspaceTarget.Root, rows, 512u).nextCursor)
            }
            shouldThrow<PlatformActionAccessException> {
                pages.resume("tree", WorkspaceTarget.Root, old, 512u)
            }.code shouldBe "stale_directory_cursor"
            val last = pages.resume("tree", WorkspaceTarget.Root, latest, 512u)
            last.items shouldBe listOf(rows.maxBy { requireNotNull(it.displayName) })
            last.nextCursor shouldBe null
            pages.clear()
        }

        test("given over 2048 rows and over 32 MiB metadata when streamed then disk spool completes and cleans up") {
            val spoolDir = createTempDirectory("saf-pages-spool-test").toFile()
            try {
                val pages = SafDirectoryPages(spoolDir = spoolDir)
                val totalRows = SafDirectoryPages.IN_MEMORY_ROW_LIMIT + 1_200
                // Also verify a 128 KiB documentId does not hit any 32 MiB cap or UTF limit.
                val paddedId = "doc-".padEnd(16 * 1024, 'x')
                val rowSequence = (0 until totalRows).asSequence().map { index ->
                    snapshot(index).copy(documentId = "$paddedId-$index")
                }

                val first = pages.begin("tree", WorkspaceTarget.Root, 512u, rowSequence)
                val collected = first.items.toMutableList()
                // Spool chunks should now exist under spoolDir before completion.
                spoolDir.listFiles().orEmpty().isNotEmpty() shouldBe true

                var cursor = first.nextCursor
                while (cursor != null) {
                    val page = pages.resume("tree", WorkspaceTarget.Root, cursor, 512u)
                    collected += page.items
                    cursor = page.nextCursor
                }

                collected.size shouldBe totalRows
                collected.first().displayName shouldBe "0.md"
                collected.map { requireNotNull(it.displayName) } shouldBe
                    (0 until totalRows).map { "$it.md" }.sorted()
                spoolDir.listFiles().orEmpty().shouldBeEmpty()
            } finally {
                spoolDir.deleteRecursively()
            }
        }

        test("given spooled listings evicted or cleared then temporary spool directories are deleted") {
            val spoolDir = createTempDirectory("saf-pages-evict-test").toFile()
            try {
                val pages = SafDirectoryPages(spoolDir = spoolDir)
                val count = SafDirectoryPages.IN_MEMORY_ROW_LIMIT + 10
                val oldCursor = requireNotNull(
                    pages.begin(
                        "tree",
                        WorkspaceTarget.Root,
                        512u,
                        (0 until count).asSequence().map(::snapshot),
                    ).nextCursor,
                )
                repeat(16) {
                    pages.first("tree", WorkspaceTarget.Root, (0..512).map(::snapshot), 512u)
                }
                shouldThrow<PlatformActionAccessException> {
                    pages.resume("tree", WorkspaceTarget.Root, oldCursor, 512u)
                }.code shouldBe "stale_directory_cursor"
                // Spooled oldest entry must have been removed from spoolDir upon LRU eviction.
                spoolDir.listFiles().orEmpty().shouldBeEmpty()

                pages.begin("tree", WorkspaceTarget.Root, 512u, (0 until count).asSequence().map(::snapshot))
                spoolDir.listFiles().orEmpty().isNotEmpty() shouldBe true
                pages.clear()
                spoolDir.listFiles().orEmpty().shouldBeEmpty()
            } finally {
                spoolDir.deleteRecursively()
            }
        }

        test("given invalid bounds or sizes when resumed then the real continuation remains usable") {
            val pages = SafDirectoryPages()
            val rows = (0..512).map(::snapshot)
            val cursor = requireNotNull(pages.first("tree", WorkspaceTarget.Root, rows, 512u).nextCursor)
            for (offset in listOf("0", "513", "999999999999")) {
                shouldThrow<PlatformActionAccessException> {
                    pages.resume("tree", WorkspaceTarget.Root, cursor.substringBeforeLast('.') + ".$offset", 512u)
                }.code shouldBe "invalid_page_cursor"
            }
            for (size in listOf(0u, 513u, UInt.MAX_VALUE)) {
                shouldThrow<PlatformActionAccessException> {
                    pages.resume("tree", WorkspaceTarget.Root, cursor, size)
                }.code shouldBe "invalid_page_size"
            }
            pages.resume("tree", WorkspaceTarget.Root, cursor, 512u).items shouldBe
                listOf(rows.maxBy { requireNotNull(it.displayName) })
        }
    }
}

private fun snapshot(index: Int) = PlatformDocumentSnapshot(
    target = WorkspaceTarget.Relative("$index.md"),
    kind = DocumentKind.FILE,
    mimeType = "text/markdown",
    length = 128uL,
    lastModifiedEpochMillis = 1000L,
    documentId = "opaque-$index",
    digest = null,
    displayName = "$index.md",
)
