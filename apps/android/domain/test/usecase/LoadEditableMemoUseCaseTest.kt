package com.lomo.domain.usecase

import com.lomo.domain.model.DraftId
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoContentKind
import com.lomo.domain.model.MemoEditDraft
import com.lomo.domain.repository.MemoEditDraftRepository
import com.lomo.domain.repository.MemoLookup
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeMediaRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class LoadEditableMemoUseCaseTest : DomainFunSpec() {
    private val current = Memo(
        id = "entry",
        content = "saved",
        rawContent = "saved",
        projectedCharCount = 5,
        timestamp = 1,
        dateKey = "2026_03_12",
        contentRevision = 4,
        fileFingerprint = "fp",
    )
    private var available: Memo? = current
    private val draft = MemoEditDraft(DraftId("original"), "entry", 4L, "fp", "unfinished")
    private var recovery: MemoEditDraft? = draft
    private val media = FakeMediaRepository()
    private val drafts = object : MemoEditDraftRepository {
        override suspend fun read() = recovery

        override suspend fun write(draft: MemoEditDraft) {
            recovery = draft
        }

        override suspend fun clear(memoId: String) {
            if (recovery?.memoId == memoId) recovery = null
        }
    }
    private val load = LoadEditableMemoUseCase(
        MemoLookup { available?.takeIf { memo -> memo.id == it } },
        drafts,
        media,
    )

    init {
        test("a matching draft recovers its buffer and attachment owner without replacing the stored baseline") {
            val session = load("entry")
            session.initialContent shouldBe "unfinished"
            session.draftId shouldBe draft.draftId
            session.snapshot.memo shouldBe current
            media.releasedDraftIds shouldBe emptyList()
        }

        for (stale in listOf(
            draft.copy(memoId = "other"),
            draft.copy(baselineRevision = 3),
            draft.copy(baselineFingerprint = "older"),
        )) {
            test(
                "an incompatible draft is retired for ${stale.memoId} / ${stale.baselineRevision} / ${stale.baselineFingerprint}",
            ) {
                recovery = stale
                val session = load("entry")
                session.initialContent shouldBe "saved"
                session.draftId shouldNotBe stale.draftId
                drafts.read() shouldBe null
                media.releasedDraftIds shouldBe listOf(stale.draftId)
            }
        }

        test("a vanished, pending or truncated memo cannot open an editor or destroy the user's draft") {
            available = null
            shouldThrow<IllegalStateException> { load("entry") }
            for (invalid in listOf(
                current.copy(contentKind = MemoContentKind.Preview),
                current.copy(isPending = true),
                current.copy(projectedCharCount = 90),
            )) {
                available = invalid
                shouldThrow<IllegalArgumentException> { load("entry") }
            }
            drafts.read() shouldBe draft
            media.releasedDraftIds shouldBe emptyList()
        }
    }
}
