package com.lomo.data.engine.sync

import com.lomo.data.sync.SyncConflictSuggestionPort
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.idleCycleStatus
import com.lomo.domain.model.RemoteSyncBackendLabel
import com.lomo.domain.model.RemoteSyncCenterFailure
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncConflictPathStatus
import com.lomo.domain.model.RemoteSyncSessionPhase
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncMergeChoice
import com.lomo.domain.model.SyncMergeSuggestion
import com.lomo.domain.repository.RemoteSyncCenterRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest

class RemoteSyncCenterRepositoryAdapterTest : DataFunSpec() {
    init {
        test("conflict details distinguish a missing version from an empty version and preserve the draft") {
            val remote = mockk<SyncControl>()
            every { remote.readArtifact("/ws", "base") } returns "# base\n".encodeToByteArray()
            every { remote.readArtifact("/ws", "local") } returns ByteArray(0)
            every { remote.readArtifact("/ws", "remote") } returns "另一份\n".encodeToByteArray()
            val center = syncCenter(remote)
            val detail = center.markdownConflictFacts("/ws", conflict, "draft")
            detail.baseBody shouldBe "# base\n"
            detail.localBody shouldBe ""
            detail.remoteBody shouldBe "另一份\n"
            detail.mergedDraft shouldBe "draft"
            detail.suggestion?.mergedText shouldBe " + 另一份\n"

            val missing = conflict.copy(localArtifactRef = null, baselineArtifactRef = null)
            val partial = center.markdownConflictFacts("/ws", missing, null)
            partial.localBody.shouldBeNull()
            partial.baseBody.shouldBeNull()
            partial.remoteBody shouldBe "另一份\n"
        }

        test("invalid UTF-8 cannot be presented as an editable markdown version") {
            val remote = mockk<SyncControl>()
            every { remote.readArtifact("/ws", any()) } returns byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            val failure = shouldThrow<RemoteSyncCenterFailure> {
                syncCenter(remote).markdownConflictFacts("/ws", conflict, null)
            }
            failure.code shouldBe "conflict_artifact_invalid_utf8"
            failure.category shouldBe "validation"
        }

        test("binary conflict metadata remains available without reading any file contents") {
            val binary = conflict.copy(path = "media/clip.bin", kind = "binary")
            val facts = syncCenter(mockk()).binaryConflictFacts("/ws", binary)
            facts.path shouldBe binary.path
            facts.localDigest shouldBe binary.localDigest
            facts.remoteDigest shouldBe binary.remoteDigest
            facts.baselineDigest shouldBe binary.baselineDigest
            facts.mimeType.shouldBeNull()
            facts.sizeBytes.shouldBeNull()
        }

        test("conflict count and phase describe the same cycle even as the next cycle starts") {
            runTest {
                val remote = mockk<SyncControl>()
                val completed = idleCycleStatus().copy(
                    hasRecord = true,
                    cycleId = "cycle-000007",
                    backendKind = "git",
                    phase = RemoteSyncCycleStatus.PHASE_COMPLETED,
                    openConflictCount = 2,
                    lastSuccessfulAtMs = 99L,
                )
                every { remote.cycleStatus("/ws") } returnsMany listOf(completed, idleCycleStatus())

                val config = syncCenter(remote).overview("/ws")
                config.backend shouldBe RemoteSyncBackendLabel.Git
                config.attentionCount shouldBe 2
                config.lastVerifiedAtEpochMillis shouldBe 99L
                config.schedulePolicyLabel shouldBe "auto:1h"
                config.session.phase shouldBe RemoteSyncSessionPhase.ConflictOpen
            }
        }

        test("a cancellation targets the active library and exposes the updated record") {
            runTest {
                val remote = mockk<SyncControl>()
                every { remote.requestCancel("/ws") } returns idleCycleStatus().copy(
                    hasRecord = true,
                    cycleId = "cycle-000009",
                    phase = RemoteSyncCycleStatus.PHASE_RUNNING,
                    cancelRequested = true,
                )
                val progress = syncCenter(remote).requestCancel("/ws")
                progress.phase shouldBe RemoteSyncSessionPhase.Cancelling
                progress.canCancel shouldBe false
            }
        }
    }

    private val conflict = RemoteSyncConflictPath(
        path = "memo/a.md",
        kind = "markdown",
        localDigest = "ld",
        remoteDigest = "rd",
        baselineDigest = "bd",
        remoteTokenPresent = true,
        localArtifactRef = "local",
        remoteArtifactRef = "remote",
        baselineArtifactRef = "base",
        status = RemoteSyncConflictPathStatus.Open,
    )
}

private fun syncCenter(remote: SyncControl): RemoteSyncCenterRepository = RemoteSyncCenterRepositoryAdapter(
    remoteSync = remote,
    suggestionPort = SyncConflictSuggestionPort { local, other, _, _, _ ->
        SyncMergeSuggestion(SyncMergeChoice.MERGE_TEXT, null, "$local + $other")
    },
    configSource = object : RemoteSyncConfigSource {
        override suspend fun backendType() = SyncBackendType.GIT

        override suspend fun schedulePolicyLabel(backend: SyncBackendType) = "auto:1h"
    },
)
