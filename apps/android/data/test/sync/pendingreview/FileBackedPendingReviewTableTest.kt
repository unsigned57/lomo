package com.lomo.data.sync.pendingreview

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class FileBackedPendingReviewTableTest :
    FunSpec({
        fun newTable(tablesDir: java.nio.file.Path): FileBackedPendingReviewTable =
            FileBackedPendingReviewTable(rootDir = tablesDir.toFile())

        fun record(backend: String, generation: String = "generation-1"): PendingSyncReviewRecord =
            PendingSyncReviewRecord(
                workspaceGeneration = generation,
                backend = backend,
                reviewKind = "SYNC_INBOX_IMPORT_REVIEW",
                timestamp = 1_725_000_000_000,
                payloadJson = """{"schemaVersion":2,"items":[]}""",
            )

        test("upserted record survives a fresh table instance load") {
            withTable { tablesDir ->
                val table = newTable(tablesDir)
                table.upsert(record(backend = "INBOX"))

                val reloaded = newTable(tablesDir)

                reloaded.getByBackend(backend = "INBOX", workspaceGeneration = "generation-1") shouldBe
                    record(backend = "INBOX")
            }
        }

        test("deleteByBackend removes only the targeted backend record") {
            withTable { tablesDir ->
                val table = newTable(tablesDir)
                table.upsert(record(backend = "INBOX"))
                table.upsert(record(backend = "GIT"))

                table.deleteByBackend(backend = "INBOX", workspaceGeneration = "generation-1")

                table.getByBackend(backend = "INBOX", workspaceGeneration = "generation-1") shouldBe null
                table.getByBackend(backend = "GIT", workspaceGeneration = "generation-1") shouldNotBe null
            }
        }

        test("clearAll removes records across backends and generations") {
            withTable { tablesDir ->
                val table = newTable(tablesDir)
                table.upsert(record(backend = "INBOX", generation = "generation-1"))
                table.upsert(record(backend = "INBOX", generation = "generation-2"))

                table.clearAll()

                table.getByBackend(backend = "INBOX", workspaceGeneration = "generation-1") shouldBe null
                val reloaded = newTable(tablesDir)
                reloaded.getByBackend(backend = "INBOX", workspaceGeneration = "generation-2") shouldBe null
            }
        }

        test("a failed write never replaces the last durable decision in the same process or after restart") {
            withTable { root ->
                val records = root.resolve("records")
                val saved = root.resolve("saved")
                val table = newTable(records)
                val original = record("INBOX")
                table.upsert(original)
                Files.move(records, saved)
                Files.writeString(records, "storage temporarily unavailable")
                shouldThrow<IOException> {
                    table.upsert(original.copy(timestamp = original.timestamp + 1))
                }
                Files.delete(records)
                Files.move(saved, records)
                table.getByBackend("INBOX", "generation-1") shouldBe original
                newTable(records).getByBackend("INBOX", "generation-1") shouldBe original
            }
        }

        test("corrupt table file is clean-slate discarded and next upsert persists") {
            withTable { tablesDir ->
                Files.writeString(tablesDir.resolve("pending_reviews.json"), "{ not json")

                val table = FileBackedPendingReviewTable(tablesDir.toFile())
                table.getByBackend(backend = "INBOX", workspaceGeneration = "generation-1") shouldBe null

                table.upsert(record(backend = "INBOX"))
                val reloaded = FileBackedPendingReviewTable(tablesDir.toFile())
                reloaded.getByBackend(backend = "INBOX", workspaceGeneration = "generation-1").shouldNotBeNull()
            }
        }
    })

private fun withTable(block: suspend (Path) -> Unit) = runTest {
    val folder = Files.createTempDirectory("lomo-pending-review")
    try {
        block(folder)
    } finally {
        folder.toFile().deleteRecursively()
    }
}
