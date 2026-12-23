package com.lomo.app.feature.conflict

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncConflictFile
import com.lomo.domain.model.SyncConflictSet
import com.lomo.domain.model.SyncReviewItem
import com.lomo.domain.model.SyncReviewSession
import com.lomo.domain.model.SyncReviewSessionKind
import com.lomo.domain.model.UnifiedSyncError
import com.lomo.domain.model.UnifiedSyncState
import io.kotest.matchers.shouldBe

class SyncConflictStateHandlerTest : AppFunSpec() {
    init {
        test("only the selected backend can open a matching conflict or review dialog") {
            val conflict = conflictSet(SyncBackendType.S3)
            val review = reviewSession(SyncBackendType.INBOX)
            val conflicts = mutableListOf<SyncConflictSet>()
            val reviews = mutableListOf<SyncReviewSession>()
            fun present(backend: SyncBackendType, state: UnifiedSyncState) {
                consumeSyncConflictState(state, backend, conflicts::add, reviews::add)
            }

            val pending = UnifiedSyncState.ReviewRequired(SyncBackendType.INBOX, review)
            val remote = UnifiedSyncState.ConflictDetected(SyncBackendType.S3, conflict)
            present(SyncBackendType.S3, pending)
            present(SyncBackendType.GIT, remote)
            present(
                SyncBackendType.GIT,
                UnifiedSyncState.Error(
                    error = UnifiedSyncError(provider = SyncBackendType.GIT, message = "git failed"),
                    timestamp = 123L,
                ),
            )
            conflicts shouldBe emptyList()
            reviews shouldBe emptyList()

            present(SyncBackendType.S3, remote)
            present(SyncBackendType.INBOX, pending)
            conflicts shouldBe listOf(conflict)
            reviews shouldBe listOf(review)
        }
    }
}

private fun conflictSet(source: SyncBackendType): SyncConflictSet = SyncConflictSet(
    source = source,
    files =
    listOf(
        SyncConflictFile(
            relativePath = "memos/2026_06_10.md",
            localContent = "local",
            remoteContent = "remote",
            isBinary = false,
        ),
    ),
    timestamp = 123L,
)

private fun reviewSession(source: SyncBackendType): SyncReviewSession = SyncReviewSession(
    source = source,
    items =
    listOf(
        SyncReviewItem(
            relativePath = "memos/2026_06_10.md",
            localContent = null,
            incomingContent = "incoming",
            isBinary = false,
        ),
    ),
    timestamp = 123L,
    kind = SyncReviewSessionKind.INITIAL_IMPORT_PREVIEW,
)
