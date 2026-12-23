package com.lomo.app.feature.synccenter

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.screen
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.RemoteSyncBackendLabel
import com.lomo.domain.model.RemoteSyncBinaryConflictFacts
import com.lomo.domain.model.RemoteSyncCenterFailure
import com.lomo.domain.model.RemoteSyncConflictPage
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncConflictPathStatus
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.RemoteSyncConflictResolveResult
import com.lomo.domain.model.RemoteSyncConflictSessionState
import com.lomo.domain.model.RemoteSyncMarkdownConflictFacts
import com.lomo.domain.model.RemoteSyncOverview
import com.lomo.domain.model.RemoteSyncSessionPhase
import com.lomo.domain.model.RemoteSyncSessionProgress
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.RemoteSyncCenterRepository
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.domain.usecase.ObserveDirectWorkspaceRootUseCase
import com.lomo.domain.usecase.RemoteSyncCenterUseCase
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCenterBehaviorTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()
    private val files = ConflictFiles()
    private val mounts = FakeEngineReadinessRepository()

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("the overview shows the current backend, active operation and conflicts") {
            runTest(dispatcher) {
                val center = openCenter()
                center.ready.overview.backend shouldBe RemoteSyncBackendLabel.Git
                center.ready.overview.session.phase shouldBe RemoteSyncSessionPhase.ConflictOpen
                center.paths shouldBe listOf("memo/a.md", "media/x.bin")
                center.showMore()
                center.paths shouldBe listOf("memo/a.md", "media/x.bin")
            }
        }

        test("following the next page includes new files once even if the pages overlap") {
            runTest(dispatcher) {
                files.nextPage = listOf(binary, markdown.copy(path = "memo/b.md"))
                val center = openCenter()
                center.showMore()
                center.paths shouldBe listOf("memo/a.md", "media/x.bin", "memo/b.md")
                center.ready.conflictPage.nextCursor.shouldBeNull()
            }
        }

        test("a different revision on the next page does not replace an outstanding choice") {
            runTest(dispatcher) {
                files.nextPage = listOf(markdown.copy(path = "memo/b.md"))
                val center = openCenter()
                center.select(markdown)
                center.draft("keep my edit")
                files.page = activePage.copy(conflictRevision = 10L)
                center.showMore()
                center.error shouldBe "conflict:conflict_revision_stale"
                center.text.mergedDraft shouldBe "keep my edit"
                center.paths shouldBe listOf("memo/a.md", "media/x.bin")
                center.applyChanges()
                files.submitted shouldBe emptyList()
            }
        }

        test("resolving a file on the first page still counts open conflicts on later pages") {
            runTest(dispatcher) {
                files.nextPage = listOf(markdown.copy(path = "memo/b.md"))
                files.totalOpen = 3
                val center = openCenter()
                center.select(markdown)
                center.choose(RemoteSyncConflictResolution.KIND_KEEP_REMOTE)
                center.applyChanges()
                center.ready.overview.attentionCount shouldBe 2
                center.showMore()
                center.paths shouldBe listOf("media/x.bin", "memo/b.md")
            }
        }

        test("a failed load exposes a retryable category and code without the private diagnostic") {
            runTest(dispatcher) {
                files.listFailure = conflictFailure("corrupt_session")
                val center = openCenter()
                center.load shouldBe SyncCenterLoadState.Failed("conflict:corrupt_session")
                files.listFailure = null
                center.refresh()
                center.paths shouldBe listOf("memo/a.md", "media/x.bin")
            }
        }

        test("a missing session differs from an existing session with no remaining files") {
            runTest(dispatcher) {
                files.page = RemoteSyncConflictPage(RemoteSyncConflictSessionState.Absent, "", 0L, emptyList(), null)
                val center = openCenter()
                center.paths shouldBe emptyList()
                center.ready.conflictPage.session shouldBe RemoteSyncConflictSessionState.Absent
                files.page = activePage.copy(items = emptyList())
                center.refresh()
                center.paths shouldBe emptyList()
                center.ready.conflictPage.session shouldBe RemoteSyncConflictSessionState.Present
                center.ready.conflictPage.sessionId shouldBe "session-1"
            }
        }

        test("changing window width keeps the selected conflict and its edited draft") {
            runTest(dispatcher) {
                val center = openCenter()
                center.select(markdown)
                center.pane shouldBe SyncCenterPane.ConflictDetail
                center.draft("my draft")
                center.resize(expanded = true)
                center.pane shouldBe SyncCenterPane.Conflicts
                center.selected shouldBe "memo/a.md"
                center.resize(expanded = false)
                center.pane shouldBe SyncCenterPane.ConflictDetail
                with(center.text) {
                    baseBody shouldBe "original"
                    localBody shouldBe "local edits"
                    remoteBody shouldBe "their edits"
                    mergedDraft shouldBe "my draft"
                }
                center.back()
                center.selected.shouldBeNull()
                center.pane shouldBe SyncCenterPane.Conflicts
            }
        }

        test("a binary selection on a tablet shows file facts and never asks for a text preview") {
            runTest(dispatcher) {
                val center = openCenter()
                center.resize(expanded = true)
                center.select(binary)
                center.pane shouldBe SyncCenterPane.Conflicts
                center.selected shouldBe "media/x.bin"
                val info = center.binaryInfo
                info.localDigest shouldBe "local-binary"
                info.remoteDigest shouldBe "remote-binary"
                info.baselineDigest shouldBe "base-binary"
                info.mimeType shouldBe "image/png"
                info.sizeBytes shouldBe 42L
                info.sourceLabel shouldBe "remote_sync"
                center.error.shouldBeNull()
            }
        }

        test("when artifact reading fails only known digests and the user's own draft remain") {
            runTest(dispatcher) {
                files.detailFailure = conflictFailure("conflict_artifact_invalid_utf8")
                val center = openCenter()
                center.select(markdown)
                center.error shouldBe "conflict:conflict_artifact_invalid_utf8"
                center.draft("unsaved")
                with(center.text) {
                    baseBody.shouldBeNull()
                    localBody.shouldBeNull()
                    remoteBody.shouldBeNull()
                    localDigest shouldBe "local-markdown"
                    mergedDraft shouldBe "unsaved"
                }
                center.select(binary)
                center.binaryInfo.sizeBytes.shouldBeNull()
                center.binaryInfo.mimeType.shouldBeNull()
                center.binaryInfo.remoteDigest shouldBe "remote-binary"
            }
        }

        test("applying a choice against the displayed revision removes just that file and updates attention") {
            runTest(dispatcher) {
                val center = openCenter()
                center.select(markdown)
                center.draft("discard this edit")
                center.choose(RemoteSyncConflictResolution.KIND_KEEP_LOCAL)
                center.applyChanges()
                files.submitted shouldBe listOf(RemoteSyncConflictResolution("memo/a.md", "keep_local"))
                center.paths shouldBe listOf("media/x.bin")
                center.selected.shouldBeNull()
                center.ready.overview.attentionCount shouldBe 1
                center.ready.conflictPage.conflictRevision shouldBe 8L
                center.ready.isResolving shouldBe false
                center.pane shouldBe SyncCenterPane.Conflicts
            }
        }

        test("no choice or an empty merge cannot overwrite content, a completed draft can") {
            runTest(dispatcher) {
                val center = openCenter()
                center.applyChanges()
                center.error shouldBe "no_resolutions_selected"
                center.select(markdown)
                center.choose(RemoteSyncConflictResolution.KIND_MERGED_BODY)
                center.applyChanges()
                center.error shouldBe "no_resolutions_selected"
                files.submitted shouldBe emptyList()
                center.draft("resolved text")
                center.applyChanges()
                files.submitted shouldBe listOf(
                    RemoteSyncConflictResolution("memo/a.md", "merged_body", "resolved text"),
                )
            }
        }

        test("a concurrent change rejects stale choices and keeps the affected files available for review") {
            runTest(dispatcher) {
                val center = openCenter()
                center.select(markdown)
                center.choose(RemoteSyncConflictResolution.KIND_KEEP_REMOTE)
                files.page = activePage.copy(conflictRevision = 8L)
                center.applyChanges()
                center.error shouldBe "conflict:conflict_revision_stale"
                center.ready.isResolving shouldBe false
                center.paths shouldBe listOf("memo/a.md", "media/x.bin")
                files.submitted shouldBe emptyList()
            }
        }

        test("cancelling targets the active library and shows the durable cancellation status") {
            runTest(dispatcher) {
                val center = openCenter()
                center.cancel()
                files.cancelledRoot shouldBe "/ws"
                center.ready.overview.session.phase shouldBe RemoteSyncSessionPhase.Cancelling
                center.ready.overview.session.canCancel shouldBe false
            }
        }

        test("a rejected cancellation leaves the conflict list usable and explains the failure") {
            runTest(dispatcher) {
                files.cancel = { throw RemoteSyncCenterFailure("sync", "cycle_not_running", "never", "private") }
                val center = openCenter()
                center.cancel()
                center.error shouldBe "sync:cycle_not_running"
                center.paths shouldBe listOf("memo/a.md", "media/x.bin")
            }
        }

        test("only a writable direct library may load conflicts or accept actions") {
            runTest(dispatcher) {
                mounts.activateWorkspace(StorageLocation("/ws"), null)
                mounts.publish(
                    EngineReadiness.ReadOnlyRecovery(
                        EngineFailureCategory.CONFLICT,
                        "memo_identity_unresolved",
                        EngineRetryDisposition.AFTER_USER_ACTION,
                        "conflict",
                    ),
                )
                val center = Center(this)
                center.refresh()
                center.load shouldBe SyncCenterLoadState.Idle
                mounts.activateWorkspace(StorageLocation("content://documents/tree/notes"), null)
                center.refresh()
                files.accessed shouldBe emptySet()
                center.mount("/ws")
                center.paths shouldBe listOf("memo/a.md", "media/x.bin")
                center.select(markdown)
                mounts.clearWorkspace()
                center.cancel()
                center.load shouldBe SyncCenterLoadState.Idle
                files.cancelledRoot.shouldBeNull()
            }
        }

        test("leaving the screen and returning to the same library preserves an unfinished resolution") {
            runTest(dispatcher) {
                val center = openCenter()
                center.select(markdown)
                center.draft("my pending change")
                center.leave()
                center.returnToScreen()
                center.selected shouldBe "memo/a.md"
                center.text.mergedDraft shouldBe "my pending change"
            }
        }

        test("a library changed while away cannot display the previous selection on return") {
            runTest(dispatcher) {
                val center = openCenter()
                center.select(markdown)
                center.draft("private")
                center.leave()
                files.page = activePage.copy(items = listOf(binary))
                center.mount("/other")
                center.returnToScreen()
                center.selected.shouldBeNull()
                center.paths shouldBe listOf("media/x.bin")
            }
        }

        test("a fresh mount of the same path never inherits selected text or a previous draft") {
            runTest(dispatcher) {
                val center = openCenter()
                center.select(markdown)
                center.draft("old private text")
                files.page = activePage.copy(items = listOf(binary))
                center.mount("/ws")
                center.paths shouldBe listOf("media/x.bin")
                center.selected.shouldBeNull()
            }
        }

        test("a late failure in the previous library cannot appear over the new overview") {
            runTest(dispatcher) {
                val finish = CompletableDeferred<Unit>()
                files.cancel = {
                    finish.await()
                    throw conflictFailure("old_workspace_error")
                }
                val center = openCenter()
                center.cancel()
                files.page = activePage.copy(items = listOf(binary))
                center.mount("/another")
                finish.complete(Unit)
                center.settle()
                center.error.shouldBeNull()
                center.paths shouldBe listOf("media/x.bin")
            }
        }
    }

    private suspend fun TestScope.openCenter() = Center(this).also { it.mount("/ws") }

    private inner class Center(private val scope: TestScope) {
        private val model = scope.screen {
            SyncCenterViewModel(
                RemoteSyncCenterUseCase(files, ObserveDirectWorkspaceRootUseCase(mounts)),
                DispatcherProvider(dispatcher),
            )
        }

        private var subscription = model.uiState.launchIn(scope.backgroundScope)

        fun leave() {
            subscription.cancel()
            settle()
        }

        fun returnToScreen() {
            subscription = model.uiState.launchIn(scope.backgroundScope)
            settle()
        }

        val load get() = model.uiState.value.load
        val pane get() = model.uiState.value.pane
        val ready get() = load.shouldBeInstanceOf<SyncCenterLoadState.Ready>()
        val paths get() = ready.conflictPage.items.map { it.path }
        val error get() = ready.lastError
        val selected get() = ready.selectedPath
        val text get() = markdownFactsFromState(ready, markdown)
        val binaryInfo get() = binaryFactsFromState(ready, binary)

        fun settle() {
            dispatcher.scheduler.runCurrent()
            dispatcher.scheduler.advanceUntilIdle()
            dispatcher.scheduler.runCurrent()
        }
        suspend fun mount(root: String) {
            mounts.activateWorkspace(StorageLocation(root), null)
            settle()
        }
        private fun act(intent: SyncCenterIntent) {
            model.onIntent(intent)
            settle()
        }

        fun refresh() = act(SyncCenterIntent.Refresh)
        fun showMore() = act(SyncCenterIntent.LoadMoreConflicts)
        fun select(item: RemoteSyncConflictPath) = act(SyncCenterIntent.SelectConflict(item.path))
        fun resize(expanded: Boolean) = act(SyncCenterIntent.SetListDetail(expanded))
        fun back() = act(SyncCenterIntent.ClearSelection)
        fun draft(text: String) = act(SyncCenterIntent.SetMergedDraft(markdown.path, text))
        fun choose(kind: String) = act(SyncCenterIntent.SetResolutionKind(markdown.path, kind))
        fun applyChanges() = act(SyncCenterIntent.ApplyResolutions)
        fun cancel() = act(SyncCenterIntent.CancelSession)
    }
}

private fun conflictFailure(code: String) = RemoteSyncCenterFailure("conflict", code, "never", "private")

private val markdown = RemoteSyncConflictPath(
    path = "memo/a.md",
    kind = "markdown",
    localDigest = "local-markdown",
    remoteDigest = "remote-markdown",
    baselineDigest = "base-markdown",
    remoteTokenPresent = true,
    localArtifactRef = "local",
    remoteArtifactRef = "remote",
    status = RemoteSyncConflictPathStatus.Open,
)
private val binary = markdown.copy(
    path = "media/x.bin",
    kind = "binary",
    localDigest = "local-binary",
    remoteDigest = "remote-binary",
    baselineDigest = "base-binary",
)
private val activePage = RemoteSyncConflictPage(
    RemoteSyncConflictSessionState.Present,
    "session-1",
    7L,
    listOf(markdown, binary),
    null,
)

private class ConflictFiles : RemoteSyncCenterRepository {
    var page = activePage
    var totalOpen = 2
    var nextPage: List<RemoteSyncConflictPath> = emptyList()
    var listFailure: RemoteSyncCenterFailure? = null
    var detailFailure: RemoteSyncCenterFailure? = null
    val accessed = mutableSetOf<String>()
    var submitted: List<RemoteSyncConflictResolution> = emptyList()
    var cancelledRoot: String? = null
    private val progress = RemoteSyncSessionProgress(RemoteSyncSessionPhase.ConflictOpen, 1, 5, true)
    var cancel: suspend () -> RemoteSyncSessionProgress = {
        progress.copy(phase = RemoteSyncSessionPhase.Cancelling, canCancel = false)
    }

    override suspend fun overview(workspaceRoot: String): RemoteSyncOverview {
        accessed.add(workspaceRoot)
        return RemoteSyncOverview(progress, RemoteSyncBackendLabel.Git, totalOpen, 1_700_000_000_000L, "interval_1h")
    }

    override suspend fun requestCancel(workspaceRoot: String): RemoteSyncSessionProgress {
        cancelledRoot = workspaceRoot
        return cancel()
    }

    override fun listConflicts(workspaceRoot: String, cursor: Int, limit: Int): RemoteSyncConflictPage {
        accessed.add(workspaceRoot)
        listFailure?.let { throw it }
        return when (cursor) {
            0 -> if (nextPage.isEmpty()) page else page.copy(nextCursor = 37)
            37 -> page.copy(items = nextPage)
            else -> error("Unknown continuation")
        }
    }

    override fun resolveConflicts(
        workspaceRoot: String,
        expectedRevision: Long,
        resolutions: List<RemoteSyncConflictResolution>,
    ): RemoteSyncConflictResolveResult {
        if (expectedRevision != page.conflictRevision) throw conflictFailure("conflict_revision_stale")
        submitted = resolutions
        page = page.copy(conflictRevision = page.conflictRevision + 1)
        return RemoteSyncConflictResolveResult(page.sessionId, page.conflictRevision, resolutions.map { it.path })
    }

    override fun markdownConflictFacts(
        workspaceRoot: String,
        path: RemoteSyncConflictPath,
        mergedDraft: String?,
    ): RemoteSyncMarkdownConflictFacts {
        check(path.isMarkdown)
        detailFailure?.let { throw it }
        return RemoteSyncMarkdownConflictFacts(
            path.path,
            path.baselineDigest,
            path.localDigest,
            path.remoteDigest,
            "original",
            "local edits",
            "their edits",
            mergedDraft,
        )
    }

    override fun binaryConflictFacts(
        workspaceRoot: String,
        path: RemoteSyncConflictPath,
    ): RemoteSyncBinaryConflictFacts {
        check(path.isBinary)
        detailFailure?.let { throw it }
        return RemoteSyncBinaryConflictFacts(
            path = path.path,
            mimeType = "image/png",
            sizeBytes = 42L,
            localDigest = path.localDigest,
            remoteDigest = path.remoteDigest,
            baselineDigest = path.baselineDigest,
            sourceLabel = "remote_sync",
        )
    }
}
