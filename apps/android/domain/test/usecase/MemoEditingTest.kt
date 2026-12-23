package com.lomo.domain.usecase

import com.lomo.domain.model.EditableMemoSnapshot
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoConstraints
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoUpdateAttempt
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeMemoMutationRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest

class MemoEditingTest : DomainFunSpec() {
    private val memo =
        Memo(
            id = "memo-1",
            timestamp = 1L,
            content = "old-content",
            rawContent = "- 10:00 old-content",
            dateKey = "2026_03_24",
            contentRevision = 1L,
            fileFingerprint = "source-fingerprint",
            projectedCharCount = "- 10:00 old-content".length.toLong(),
        )

    private val repository = FakeMemoMutationRepository(listOf(memo))
    private val edits = EditMemoUseCase(repository)

    private fun edit(content: String) = MemoUpdateAttempt(
        MemoOperationId("update-test"),
        com.lomo.domain.model.DraftId("draft-test"),
        EditableMemoSnapshot.fromFullSnapshot(memo),
        content,
    )

    init {
        test("blank and oversized edits leave the existing memo intact") {
            runTest {
                for (content in listOf("   ", "x".repeat(MemoConstraints.MAX_MEMO_LENGTH + 1))) {
                    withClue("length = ${content.length}") {
                        shouldThrow<MemoValidationException> { edits.update(edit(content)) }
                        repository.memos shouldBe listOf(memo)
                    }
                }
            }
        }

        test("editing replaces the text without changing the memo identity") {
            runTest {
                edits.update(edit("new-content"))
                repository.memos.map { it.id to it.content } shouldBe listOf("memo-1" to "new-content")
            }
        }
    }
}
