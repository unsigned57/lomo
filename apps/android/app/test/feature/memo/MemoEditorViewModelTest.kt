package com.lomo.app.feature.memo

import com.lomo.app.feature.common.MemoImageImporter
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeAppConfigRepository
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeMediaRepository
import com.lomo.app.testing.fakes.FakeMemoMutationRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.app.testing.fakes.FakeWorkspaceMutationLease
import com.lomo.app.testing.screen
import com.lomo.app.testing.verifiedEditSession
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.DraftMediaReconciliation
import com.lomo.domain.model.DraftStagedMediaRef
import com.lomo.domain.model.EngineDiagnosticEvent
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoCreateAttempt
import com.lomo.domain.model.MemoCreateDraft
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.MediaRepository
import com.lomo.domain.repository.MemoCreateDraftRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.usecase.CreateMemoUseCase
import com.lomo.domain.usecase.DraftMediaUseCase
import com.lomo.domain.usecase.EditMemoUseCase
import com.lomo.domain.usecase.MemoCreateDraftUseCase
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MemoEditorViewModelTest : AppFunSpec() {
    private val testDispatcher = StandardTestDispatcher()

    private val drafts = Drafts()
    private val store = FakeMemoStore()
    private val writes = EditorWrites(store)
    private val media = EditorMedia()
    private val readiness = FakeEngineReadinessRepository()
    private val diagnostics = FakeEngineDiagnosticsRecorder()

    init {
        extension(MainDispatcherExtension(testDispatcher))

        test("reopening the editor restores the text and its existing attachment owner") {
            runTest {
                val first = editor()
                advanceUntilIdle()
                first.saveDraft("draft A")
                advanceUntilIdle()

                val reopened = editor()
                advanceUntilIdle()
                reopened.state.value.draftText shouldBe "draft A"
                reopened.state.value.draftId shouldBe DraftId("recovered-create-draft")
            }
        }

        test("clearing a draft survives reopening") {
            runTest {
                val first = editor()
                advanceUntilIdle()
                first.saveDraft("")
                advanceUntilIdle()

                first.state.value.draftText shouldBe ""
                val reopened = editor()
                advanceUntilIdle()
                reopened.state.value.draftText shouldBe ""
                drafts.read() shouldBe null
            }
        }

        test("the editor is usable during recovery and a late read cannot overwrite new input") {
            runTest {
                val gate = CompletableDeferred<Unit>()
                drafts.readGate = gate
                val viewModel = editor()
                testScheduler.runCurrent()
                viewModel.state.value.draftText shouldBe ""
                viewModel.saveDraft("just typed")
                testScheduler.runCurrent()
                gate.complete(Unit)
                advanceUntilIdle()
                viewModel.state.value.draftText shouldBe "just typed"
                drafts.read()?.content shouldBe "just typed"
            }
        }

        test("opening shows recovered text immediately and reports missing photos when the library becomes ready") {
            runTest {
                readiness.publish(EngineReadiness.Opening)
                media.storage.reconcileResult = DraftMediaReconciliation(
                    DraftId("recovered-create-draft"),
                    listOf(DraftStagedMediaRef("missing-photo", "images/trip.png", false)),
                )
                val model = editor()
                advanceUntilIdle()
                model.state.value.draftText shouldBe "initial draft"
                model.state.value.errorMessage shouldBe null

                readiness.publish(EngineReadiness.Ready)
                advanceUntilIdle()
                model.state.value.draftText shouldBe "initial draft"
                model.state.value.errorMessage shouldContain "images/trip.png"
            }
        }

        test("failure to clear a draft after saving is visible without inviting a duplicate submission") {
            runTest {
                val model = editor()
                advanceUntilIdle()
                drafts.clearFailure = IllegalStateException("draft storage is read-only")
                val id = MemoEditorSubmissionId(203)
                model.submissions.create(id, "submitted", null) {}
                advanceUntilIdle()
                model.submissions.await(id) shouldBe true
                writes.committed.single().content shouldBe "submitted"
                model.state.value.errorMessage shouldContain "draft storage is read-only"
            }
        }

        test("a completed save never reopens the submitted text while draft storage catches up") {
            runTest {
                val model = editor()
                model.saveDraft("submitted")
                advanceUntilIdle()
                val allowRemoval = CompletableDeferred<Unit>()
                drafts.clearGate = allowRemoval
                val id = MemoEditorSubmissionId(202)
                model.submissions.create(id, "submitted", null) {}
                val reopened = async {
                    model.submissions.await(id) shouldBe true
                    drafts.read()?.content
                }
                advanceUntilIdle()
                allowRemoval.complete(Unit)
                reopened.await() shouldBe null
                writes.committed.single().content shouldBe "submitted"
            }
        }

        test("create submission stays pending until the durable use case commits") {
            runTest {
                val gate = CompletableDeferred<Unit>()
                writes.gate = gate
                val viewModel = editor()
                val submissionId = MemoEditorSubmissionId(101L)

                viewModel.submissions.create(
                    submissionId = submissionId,
                    content = "new memo",
                    timestampMillis = null,
                    onAccepted = {},
                )
                val terminal = async { viewModel.submissions.await(submissionId) }
                testScheduler.runCurrent()

                viewModel.submissions.state.value shouldBe MemoEditorSubmissionState.Submitting(submissionId)
                terminal.isCompleted shouldBe false

                gate.complete(Unit)
                advanceUntilIdle()

                terminal.await() shouldBe true
                viewModel.submissions.state.value shouldBe MemoEditorSubmissionState.Committed(submissionId)
            }
        }

        test("given engine acceptance before durability then the identity is forwarded without acknowledging success") {
            runTest {
                val gate = CompletableDeferred<Unit>()
                writes.gate = gate
                val viewModel = editor()
                val submissionId = MemoEditorSubmissionId(103L)
                val acceptedIds = mutableListOf<String>()
                viewModel.submissions.create(
                    submissionId = submissionId,
                    content = "accepted memo",
                    timestampMillis = 123L,
                    onAccepted = acceptedIds::add,
                )
                testScheduler.runCurrent()

                acceptedIds shouldBe listOf("admitted")
                viewModel.submissions.state.value shouldBe MemoEditorSubmissionState.Submitting(submissionId)
                viewModel.submissions.committedMemo(submissionId) shouldBe null

                gate.complete(Unit)
                advanceUntilIdle()
                viewModel.submissions.await(submissionId) shouldBe true
                viewModel.submissions.committedMemo(submissionId)?.id shouldBe acceptedIds.single()
            }
        }

        test("createMemo failure surfaces throwable message and preserves draft") {
            runTest {
                writes.failure = IllegalStateException("create failed")
                val viewModel = editor()
                viewModel.saveDraft("keep me")
                advanceUntilIdle()

                viewModel.submissions.create(
                    submissionId = MemoEditorSubmissionId(102L),
                    content = "new memo",
                    timestampMillis = null,
                    onAccepted = {},
                )
                advanceUntilIdle()

                viewModel.state.value.errorMessage shouldBe "create failed"
                viewModel.state.value.draftText shouldBe "keep me"
                viewModel.submissions.state.value shouldBe
                    MemoEditorSubmissionState.Failed(MemoEditorSubmissionId(102L))
            }
        }

        test("given a failed create when its unchanged draft retries then identity and chronology are preserved") {
            runTest {
                val viewModel = editor()
                writes.failure = IllegalStateException("host disconnected")
                viewModel.submissions.create(
                    MemoEditorSubmissionId(700L),
                    "same draft",
                    timestampMillis = null,
                    onAccepted = {},
                )
                advanceUntilIdle()
                writes.failure = null
                viewModel.submissions.create(
                    MemoEditorSubmissionId(701L),
                    "same draft",
                    timestampMillis = null,
                    onAccepted = {},
                )
                advanceUntilIdle()
                writes.attempts.shouldHaveSize(2)
                writes.attempts.first() shouldBe writes.attempts.last()
                viewModel.submissions.state.value shouldBe MemoEditorSubmissionState.Committed(
                    MemoEditorSubmissionId(701L),
                )
            }
        }

        test("createMemo forwards supplied backfill timestamp") {
            runTest {
                val viewModel = editor()
                val timestampMillis = 1_777_777_777_000L

                viewModel.submissions.create(
                    submissionId = MemoEditorSubmissionId(2L),
                    content = "backfilled memo",
                    timestampMillis = timestampMillis,
                    onAccepted = {},
                )
                advanceUntilIdle()

                writes.committed.single().content shouldBe "backfilled memo"
                writes.committed.single().timestamp shouldBe timestampMillis
            }
        }

        test("updateMemo failure maps to user-facing error") {
            runTest {
                val viewModel = editor()
                val memo = collectionMemo("memo-update")
                store.updateMemoFailure = IllegalStateException("update failed")

                val submissionId = MemoEditorSubmissionId(3L)
                viewModel.submissions.update(submissionId, memo.verifiedEditSession(), "updated")
                advanceUntilIdle()

                viewModel.state.value.errorMessage shouldBe "update failed"
                viewModel.submissions.state.value shouldBe MemoEditorSubmissionState.Failed(submissionId)
            }
        }

        test("saving an edit changes the note and leaves the separate create draft alone") {
            runTest {
                val model = editor()
                val memo = collectionMemo("memo-update-success")
                store.setActiveMemos(listOf(memo))
                advanceUntilIdle()

                val id = MemoEditorSubmissionId(4L)
                model.submissions.update(id, memo.verifiedEditSession(), "updated")
                advanceUntilIdle()
                model.submissions.await(id) shouldBe true
                store.findActiveMemoById(memo.id)?.content shouldBe "updated"
                drafts.read()?.content shouldBe "initial draft"
            }
        }

        test("a batch of images is inserted in the order selected") {
            runTest {
                val viewModel = editor()
                val uri1 = imageUri("content://memo-editor/multi-1")
                val uri2 = imageUri("content://memo-editor/multi-2")
                media.photos["content://memo-editor/multi-1"] =
                    StorageLocation("images/multi-1.jpg")
                media.photos["content://memo-editor/multi-2"] =
                    StorageLocation("images/multi-2.jpg")
                var savedPaths: List<String>? = null

                viewModel.saveImages(
                    uris = listOf(uri1, uri2),
                    draftId = viewModel.state.value.draftId,
                    onResult = { savedPaths = it },
                    onError = null,
                )
                advanceUntilIdle()
                savedPaths shouldBe listOf("images/multi-1.jpg", "images/multi-2.jpg")
            }
        }

        test("saveImage cache sync failure sets prefixed error and invokes onError") {
            runTest {
                val viewModel = editor()
                val uri = imageUri("content://memo-editor/image-2")
                media.saveException = IllegalStateException("cache failed")
                var savedPath: String? = null
                var onErrorCalled = false

                viewModel.saveImages(
                    uris = listOf(uri),
                    draftId = viewModel.state.value.draftId,
                    onResult = { paths -> savedPath = paths.single() },
                    onError = { onErrorCalled = true },
                )
                advanceUntilIdle()

                savedPath shouldBe null
                viewModel.state.value.errorMessage shouldBe "Failed to save image: cache failed"
                onErrorCalled shouldBe true
            }
        }

        test("clearError clears existing error message") {
            runTest {
                writes.failure = IllegalStateException("create failed")
                val viewModel = editor()

                viewModel.submissions.create(
                    MemoEditorSubmissionId(5L),
                    "new memo",
                    timestampMillis = null,
                    onAccepted = {},
                )
                advanceUntilIdle()
                viewModel.state.value.errorMessage shouldBe "create failed"

                viewModel.clearError()

                viewModel.state.value.errorMessage shouldBe null
            }
        }

        test("discardInputs failure maps to prefixed error") {
            runTest {
                val viewModel = editor()
                media.discardException = IllegalStateException("discard failed")

                viewModel.discardInputs(viewModel.state.value.draftId)
                advanceUntilIdle()

                viewModel.state.value.errorMessage shouldBe "Failed to discard input: discard failed"
            }
        }

        test("given a submission that never acknowledges then a stalled diagnostic is recorded") {
            runTest {
                val viewModel = editor()
                writes.gate = CompletableDeferred()

                viewModel.submissions.create(
                    submissionId = MemoEditorSubmissionId(1L),
                    content = "hanging memo",
                    timestampMillis = null,
                    onAccepted = {},
                )
                advanceTimeBy(1_000L)
                diagnostics.events.value.filterIsInstance<EngineDiagnosticEvent.Stalled>()
                    .shouldBeEmpty()

                advanceTimeBy(30_000L)

                val stalled = diagnostics.events.value.filterIsInstance<EngineDiagnosticEvent.Stalled>()
                stalled shouldHaveSize 1
                stalled[0].label shouldBe "editor.submit"
                viewModel.submissions.state.value
                    .shouldBeInstanceOf<MemoEditorSubmissionState.Submitting>()

                writes.gate?.complete(Unit)
                advanceUntilIdle()
            }
        }
    }

    private fun TestScope.editor() = screen {
        val settings = FakeAppConfigRepository().apply {
            setLocation(StorageArea.ROOT, StorageLocation("/workspace"))
        }
        MemoEditorViewModel(
            createMemoUseCase = CreateMemoUseCase(writes, settings, FakeWorkspaceMutationLease(readiness)),
            edits = EditMemoUseCase(writes),
            imageImporter = MemoImageImporter(media),
            drafts = MemoCreateDraftUseCase(drafts),
            media = DraftMediaUseCase(media, readiness),
            diagnostics = diagnostics,
        )
    }

    private class Drafts : MemoCreateDraftRepository {
        private var stored: MemoCreateDraft? = MemoCreateDraft(DraftId("recovered-create-draft"), "initial draft")
        var readGate: CompletableDeferred<Unit>? = null
        var clearFailure: Exception? = null
        var clearGate: CompletableDeferred<Unit>? = null

        override suspend fun read(): MemoCreateDraft? {
            val snapshot = stored
            readGate?.await()
            return snapshot
        }

        override suspend fun write(draft: MemoCreateDraft) {
            stored = draft
        }

        override suspend fun clear() {
            clearFailure?.let { throw it }
            clearGate?.await()
            stored = null
        }
    }

    private class EditorWrites(store: FakeMemoStore) : MemoMutationRepository by FakeMemoMutationRepository(store) {
        var failure: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null
        val attempts = mutableListOf<MemoCreateAttempt>()
        val committed = mutableListOf<Memo>()

        override suspend fun saveMemo(attempt: MemoCreateAttempt, onAccepted: (String) -> Unit): Memo {
            attempts += attempt
            val memo = collectionMemo("admitted", attempt.content).copy(timestamp = attempt.timestampMillis)
            onAccepted(memo.id)
            gate?.await()
            failure?.let { throw it }
            committed += memo
            return memo
        }
    }

    private class EditorMedia(val storage: FakeMediaRepository = FakeMediaRepository()) : MediaRepository by storage {
        val photos = mutableMapOf<String, StorageLocation>()
        var saveException: Throwable? = null
        var discardException: Throwable? = null

        override suspend fun importImage(source: StorageLocation, draftId: DraftId): StorageLocation {
            saveException?.let { throw it }
            return photos.getValue(source.raw)
        }

        override suspend fun releaseDraftLeases(draftId: DraftId) {
            discardException?.let { throw it }
            storage.releaseDraftLeases(draftId)
        }
    }
}

private fun imageUri(value: String): android.net.Uri = mockk<android.net.Uri>().also { uri ->
    every { uri.toString() } returns value
}
