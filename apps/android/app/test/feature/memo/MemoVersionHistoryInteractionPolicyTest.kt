package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.MemoRevision
import com.lomo.domain.model.MemoRevisionLifecycleState
import io.kotest.matchers.shouldBe

class MemoVersionHistoryInteractionPolicyTest : AppFunSpec() {
    init {
        test("current revision uses a static highlighted card") {
            val presentation =
                resolveVersionHistoryCardPresentation(
                    version = revision(id = "current", isCurrent = true),
                    isRestoreInProgress = false,
                    restoringRevisionId = null,
                )

            (presentation.interaction) shouldBe (VersionHistoryCardInteraction.Static)
            (presentation.highlight) shouldBe (VersionHistoryCardHighlight.Current)
            (presentation.isBusy) shouldBe (false)
        }
    }

    init {
        test("historical revision uses tappable restore card when idle") {
            val presentation =
                resolveVersionHistoryCardPresentation(
                    version = revision(id = "historical", isCurrent = false),
                    isRestoreInProgress = false,
                    restoringRevisionId = null,
                )

            (presentation.interaction) shouldBe (VersionHistoryCardInteraction.Restore)
            (presentation.highlight) shouldBe (VersionHistoryCardHighlight.Standard)
            (presentation.isBusy) shouldBe (false)
        }
    }

    init {
        test("restore in progress turns non-target historical revisions into static cards") {
            val presentation =
                resolveVersionHistoryCardPresentation(
                    version = revision(id = "historical", isCurrent = false),
                    isRestoreInProgress = true,
                    restoringRevisionId = "another",
                )

            (presentation.interaction) shouldBe (VersionHistoryCardInteraction.Static)
            (presentation.highlight) shouldBe (VersionHistoryCardHighlight.Standard)
            (presentation.isBusy) shouldBe (false)
        }
    }

    init {
        test("restore target is marked busy while restore is in progress") {
            val presentation =
                resolveVersionHistoryCardPresentation(
                    version = revision(id = "historical", isCurrent = false),
                    isRestoreInProgress = true,
                    restoringRevisionId = "historical",
                )

            (presentation.interaction) shouldBe (VersionHistoryCardInteraction.Static)
            (presentation.highlight) shouldBe (VersionHistoryCardHighlight.Standard)
            (presentation.isBusy) shouldBe (true)
        }
    }
}

private fun revision(id: String, isCurrent: Boolean): MemoRevision = MemoRevision(
    revisionId = id,
    memoId = "memo-1",
    createdAt = 1L,
    lifecycleState = MemoRevisionLifecycleState.ACTIVE,
    memoContent = "content-$id",
    isCurrent = isCurrent,
)
