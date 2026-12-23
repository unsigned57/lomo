package com.lomo.domain.usecase

import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.MemoConstraints
import com.lomo.domain.model.MemoCreateAttempt
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeDirectorySettingsRepository
import com.lomo.domain.testing.fakes.FakeEngineReadinessRepository
import com.lomo.domain.testing.fakes.FakeMemoMutationRepository
import com.lomo.domain.testing.fakes.FakeWorkspaceMutationLease
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import kotlinx.coroutines.test.runTest

class CreateMemoUseCaseTest : DomainFunSpec() {
    private val memoRepository = FakeMemoMutationRepository()
    private val directorySettingsRepository = FakeDirectorySettingsRepository()
    private val engineReadinessRepository = FakeEngineReadinessRepository()
    private val workspaceMutationLease =
        FakeWorkspaceMutationLease(engineReadiness = engineReadinessRepository)
    private val useCase =
        CreateMemoUseCase(
            memoRepository,
            directorySettingsRepository,
            workspaceMutationLease,
        )

    private val attempt = MemoCreateAttempt(
        MemoOperationId("create-test"),
        com.lomo.domain.model.DraftId("draft-test"),
        "meaningful note",
        456L,
    )

    init {
        test("read-only recovery rejects new notes before admission") {
            runTest {
                engineReadinessRepository.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        category = EngineFailureCategory.PERMISSION,
                        code = "saf_grant_revoked",
                        retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                        diagnostic = "Workspace permission is no longer available",
                    ),
                )
                directorySettingsRepository.setLocation(StorageArea.ROOT, StorageLocation("/workspace"))
                val blocked = shouldThrow<IllegalStateException> { useCase(attempt) { error("unexpected admission") } }
                blocked.message.shouldContain("read-only recovery")
                memoRepository.memos shouldBe emptyList()
            }
        }

        test("the old workspace cannot receive a new note during a switch") {
            runTest {
                directorySettingsRepository.setLocation(StorageArea.ROOT, StorageLocation("/workspace"))
                val blocked = workspaceMutationLease.withExclusiveTransition {
                    shouldThrow<IllegalStateException> { useCase(attempt) { error("unexpected admission") } }
                }
                blocked.message.shouldContain("switch is in progress")
                memoRepository.memos shouldBe emptyList()
            }
        }

        test("a missing root requires folder selection before saving") {
            runTest {
                val error = shouldThrow<IllegalStateException> { useCase(attempt) { error("unexpected admission") } }
                error.message shouldBe "Please select a folder first"
                memoRepository.memos shouldBe emptyList()
            }
        }

        test("an empty or oversized note is never admitted, and a note at the limit saves in full") {
            runTest {
                directorySettingsRepository.setLocation(StorageArea.ROOT, StorageLocation("/workspace"))
                val limit = "x".repeat(MemoConstraints.MAX_MEMO_LENGTH)
                for (text in listOf(" \n\t", limit + "x")) {
                    val invalid = shouldThrow<MemoValidationException> {
                        useCase(attempt.copy(content = text)) { error("invalid content was admitted") }
                    }
                    invalid.message.shouldNotBeBlank()
                    memoRepository.memos shouldBe emptyList()
                }
                val saved = useCase(attempt.copy(content = limit)) {}
                saved.content shouldBe limit
                memoRepository.memos.single().content shouldBe limit
            }
        }

        test("the accepted id opens the saved note with its submitted content and time") {
            runTest {
                directorySettingsRepository.setLocation(StorageArea.ROOT, StorageLocation("/workspace"))
                val accepted = mutableListOf<String>()
                val saved = useCase(attempt) { accepted += it }
                saved.id.shouldNotBeBlank()
                accepted shouldBe listOf(saved.id)
                saved.content shouldBe "meaningful note"
                saved.timestamp shouldBe 456L
                memoRepository.memos shouldBe listOf(saved)
            }
        }
    }
}
