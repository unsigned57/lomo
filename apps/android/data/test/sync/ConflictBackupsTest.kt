package com.lomo.data.sync

import android.content.Context
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.withDataModules
import com.lomo.domain.repository.SyncConflictBackupRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.koin.core.Koin
import java.io.File
import java.io.IOException

class ConflictBackupsTest : DataFunSpec() {
    init {
        test("resolving several versions immediately keeps the five most recent local copies") {
            runTest {
                withDataModules {
                    for (version in 1..7) {
                        backup("年记/note.md" to "local $version\n")
                    }
                    copies("年记/note.md") shouldContainExactlyInAnyOrder (3..7).map { "local $it\n" }
                }
            }
        }

        test("an invalid path is rejected before a new batch is created") {
            runTest {
                withDataModules {
                    backup("note.md" to "kept")
                    shouldThrow<IllegalArgumentException> {
                        backup("note.md" to "new", "../other.md" to "invalid")
                    }
                    copies("note.md") shouldBe listOf("kept")
                    get<Context>().filesDir.resolve("sync_conflict_backups/other.md").exists() shouldBe false
                }
            }
        }

        test("a failed batch cannot publish a partial copy or replace the last complete backup") {
            runTest {
                withDataModules {
                    backup("note.md" to "original")
                    shouldThrow<IOException> {
                        backup("note.md" to "incomplete", "day" to "file", "day/another.md" to "conflicting path")
                    }
                    copies("note.md") shouldBe listOf("original")
                    copies("day") shouldBe emptyList()
                }
            }
        }
    }
}

private suspend fun Koin.backup(vararg entries: Pair<String, String>) {
    get<SyncConflictBackupRepository>().backupFiles(entries.toMap())
}

private fun Koin.copies(relative: String): List<String> {
    val root = File(get<Context>().filesDir, "sync_conflict_backups")
    return requireNotNull(root.listFiles()).map { it.resolve(relative) }.filter(File::isFile).map { it.readText() }
}
