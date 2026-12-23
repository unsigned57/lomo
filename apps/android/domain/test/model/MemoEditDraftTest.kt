package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow

class MemoEditDraftTest : DomainFunSpec() {
    init {
        test("given incomplete or oversized facts when a draft is constructed then validation fails") {
            shouldThrow<IllegalArgumentException> {
                MemoEditDraft(DraftId("draft-1"), "", 1L, "fp", "body")
            }
            shouldThrow<IllegalArgumentException> {
                MemoEditDraft(DraftId("draft-1"), "memo", 0L, "fp", "body")
            }
            shouldThrow<IllegalArgumentException> {
                MemoEditDraft(DraftId("draft-1"), "memo", 1L, "", "body")
            }
            shouldThrow<IllegalArgumentException> {
                MemoEditDraft(DraftId("draft-1"), "memo", 1L, "fp", "x".repeat(MemoConstraints.MAX_MEMO_LENGTH + 1))
            }
        }
    }
}
