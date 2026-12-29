package com.lomo.data.repository

import com.lomo.data.engine.sync.RemoteSyncCycleRequest
import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.sync.pendingreview.FileBackedPendingReviewTable
import com.lomo.data.sync.pendingreview.PendingSyncReviewRecord
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.SyncStateResetRepository
import io.kotest.matchers.shouldBe
import java.io.File

class SyncStateResetRepositoryImplTest : DataFunSpec() {
    init {
        test("reset clears pending reviews and sync status only for the mounted workspace") {
            workspaceTest { root ->
                val first = root.resolve("first")
                val second = root.resolve("second")
                val sync = get<RemoteSyncRepository>()
                val reset = get<SyncStateResetRepository>()
                val pending = get<FileBackedPendingReviewTable>()
                val engine = get<EngineReadinessRepository>()
                val review = PendingSyncReviewRecord("gen-1", "GIT", "SYNC_INBOX_IMPORT_REVIEW", 1L, "{}")

                pending.upsert(review)
                reset.resetWorkspaceScopedSyncState()
                pending.getByBackend("GIT", "gen-1") shouldBe null

                openLibrary(first)
                saveNote("first note")
                sync.runCycle(newGitTarget(first, root.resolve("one.git")))
                val firstStatus = sync.cycleStatus(first.path)
                firstStatus.hasRecord shouldBe true
                engine.clearWorkspace()

                openLibrary(second)
                saveNote("second note")
                sync.runCycle(newGitTarget(second, root.resolve("two.git")))
                sync.cycleStatus(second.path).hasRecord shouldBe true
                pending.upsert(review)
                pending.getByBackend("GIT", "gen-1") shouldBe review
                reset.resetWorkspaceScopedSyncState()
                sync.cycleStatus(second.path).hasRecord shouldBe false
                pending.getByBackend("GIT", "gen-1") shouldBe null
                engine.clearWorkspace()

                openLibrary(first)
                sync.cycleStatus(first.path) shouldBe firstStatus
            }
        }
    }
}

private fun newGitTarget(notes: File, remote: File): RemoteSyncCycleRequest {
    requireNotNull(remote.parentFile).git("init", "--bare", "--initial-branch=main", "--template=", remote.path)
    return RemoteSyncCycleRequest(
        workspaceRoot = notes.path,
        backendKind = "git",
        endpointUrl = remote.path,
        gitBranch = "main",
        gitAuthorName = "Lomo",
        gitAuthorEmail = "fixture@lomo.local",
        remoteDatasetId = "workspace-tests",
    )
}

private fun File.git(vararg arguments: String): ByteArray {
    val process = ProcessBuilder("git", *arguments).directory(this).redirectErrorStream(true).start()
    val output = process.inputStream.use { it.readBytes() }
    check(process.waitFor() == 0) { output.decodeToString() }
    return output
}
