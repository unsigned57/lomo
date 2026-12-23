package com.lomo.data.repository

import com.lomo.data.engine.sync.RemoteSyncRepository
import com.lomo.data.engine.sync.newGitTarget
import com.lomo.data.sync.pendingreview.FileBackedPendingReviewTable
import com.lomo.data.sync.pendingreview.PendingSyncReviewRecord
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.SyncStateResetRepository
import io.kotest.matchers.shouldBe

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
