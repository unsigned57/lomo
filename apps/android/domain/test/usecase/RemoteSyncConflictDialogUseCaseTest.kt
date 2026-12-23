package com.lomo.domain.usecase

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
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncConflictFile
import com.lomo.domain.model.SyncConflictResolution
import com.lomo.domain.model.SyncConflictResolutionChoice
import com.lomo.domain.model.SyncMergeChoice
import com.lomo.domain.model.SyncMergeSuggestion
import com.lomo.domain.repository.RemoteSyncCenterRepository
import com.lomo.domain.repository.SyncConflictBackupRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeEngineReadinessRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

class RemoteSyncConflictDialogUseCaseTest : DomainFunSpec() {
    init {
        test("a previous session cannot inspect or resolve a new library mounted at the same path") {
            val repository = FakeRemoteSyncCenterRepository(
                pages = listOf(page(9, listOf(openMarkdown("a.md")))),
            )
            val engine = FakeEngineReadinessRepository()
            val center = RemoteSyncCenterUseCase(repository, ObserveDirectWorkspaceRootUseCase(engine))
            center.sessions.first().shouldBeNull()
            engine.activateWorkspace(StorageLocation("/notes"), null)
            val previous = center.sessions.first().shouldNotBeNull()
            engine.activateWorkspace(StorageLocation("/notes"), null)
            val choice = RemoteSyncConflictResolution("a.md", "keep_local")
            shouldThrow<CancellationException> { previous.overview() }
            shouldThrow<CancellationException> { previous.resolve(9, listOf(choice)) }
            repository.lastResolutions.shouldBeNull()
            val active = center.sessions.first().shouldNotBeNull()
            active.resolve(9, listOf(choice)).appliedPaths shouldBe listOf("a.md")
            engine.clearWorkspace()
            shouldThrow<CancellationException> { active.cancel() }
        }

        test("a conflict review follows continuations, omitting resolved files and duplicate paths") {
            val repository = FakeRemoteSyncCenterRepository(
                pages = listOf(
                    page(9, listOf(openMarkdown("a.md"), resolvedMarkdown("closed.md")), nextCursor = 14),
                    page(9, listOf(openMarkdown("a.md"), openBinary("media/b.png"))),
                ),
            )
            val review = RemoteSyncConflictDialogUseCase(repository, RecordingWorkspace(), repository.backups)
            review.loadOpenSession("/ws").shouldNotBeNull().conflictSet.files.map { it.relativePath } shouldBe
                listOf("a.md", "media/b.png")
        }

        test("a revision change or a different session between pages cannot produce a mixed review") {
            val first = page(9, listOf(openMarkdown("a.md")), nextCursor = 14)
            val second = page(9, listOf(openMarkdown("b.md")))
            for (changed in listOf(second.copy(conflictRevision = 10), second.copy(sessionId = "other"))) {
                val repository = FakeRemoteSyncCenterRepository(pages = listOf(first, changed))
                val review = RemoteSyncConflictDialogUseCase(repository, RecordingWorkspace(), repository.backups)
                val failure = shouldThrow<RemoteSyncCenterFailure> { review.loadOpenSession("/ws") }
                failure.code shouldBe "conflict_revision_stale"
            }
        }

        test("an invalid continuation must not silently truncate the review") {
            val repository = FakeRemoteSyncCenterRepository(
                pages = listOf(page(9, listOf(openMarkdown("a.md")), nextCursor = 0)),
            )
            val review = RemoteSyncConflictDialogUseCase(repository, RecordingWorkspace(), repository.backups)
            val failure = shouldThrow<RemoteSyncCenterFailure> { review.loadOpenSession("/ws") }
            failure.code shouldBe "conflict_page_cursor_invalid"
        }

        test("loadOpenSession maps open markdown bodies and backend label") {
            val repo =
                FakeRemoteSyncCenterRepository(
                    backend = RemoteSyncBackendLabel.S3,
                    pages =
                    listOf(
                        page(
                            revision = 7,
                            items =
                            listOf(
                                openMarkdown("memos/a.md"),
                                openBinary("images/p.jpg"),
                                resolvedMarkdown("memos/done.md"),
                            ),
                        ),
                    ),
                    markdownBodies =
                    mapOf(
                        "memos/a.md" to ("local-a" to "remote-a"),
                    ),
                )
            val useCase = RemoteSyncConflictDialogUseCase(repo, RecordingWorkspace(), repo.backups)

            val session = useCase.loadOpenSession("/ws")

            session.shouldNotBeNull()
            session.workspaceRoot shouldBe "/ws"
            session.conflictRevision shouldBe 7
            session.conflictSet.source shouldBe SyncBackendType.S3
            session.conflictSet.files shouldBe
                listOf(
                    SyncConflictFile(
                        relativePath = "memos/a.md",
                        localContent = "local-a",
                        remoteContent = "remote-a",
                        isBinary = false,
                    ),
                    SyncConflictFile(
                        relativePath = "images/p.jpg",
                        localContent = null,
                        remoteContent = null,
                        isBinary = true,
                    ),
                )
        }

        test("loadOpenSession returns null when no open paths") {
            val repo =
                FakeRemoteSyncCenterRepository(
                    pages = listOf(page(revision = 1, items = listOf(resolvedMarkdown("x.md")))),
                )
            val useCase = RemoteSyncConflictDialogUseCase(repo, RecordingWorkspace(), repo.backups)

            useCase.loadOpenSession("/ws").shouldBeNull()
        }

        test("loadOpenSession returns null for blank workspace") {
            val repo = FakeRemoteSyncCenterRepository()
            val useCase = RemoteSyncConflictDialogUseCase(repo, RecordingWorkspace(), repo.backups)

            useCase.loadOpenSession("   ").shouldBeNull()
        }

        test("resolving the remaining files refreshes the workspace at the reviewed revision") {
            val repo =
                FakeRemoteSyncCenterRepository(
                    backend = RemoteSyncBackendLabel.Git,
                    pages =
                    listOf(
                        page(
                            revision = 3,
                            items = listOf(openMarkdown("memos/a.md"), openMarkdown("memos/b.md")),
                        ),
                    ),
                    markdownBodies =
                    mapOf(
                        "memos/a.md" to ("L" to "R"),
                        "memos/b.md" to ("L2" to "R2"),
                    ),
                    postResolvePages = listOf(page(revision = 4, items = emptyList())),
                )
            val memos = RecordingWorkspace()
            val useCase = RemoteSyncConflictDialogUseCase(repo, memos, repo.backups)
            val session = useCase.loadOpenSession("/ws").shouldNotBeNull()

            val result = useCase.resolve(
                session = session,
                resolution =
                SyncConflictResolution(
                    mapOf(
                        "memos/a.md" to SyncConflictResolutionChoice.KEEP_LOCAL,
                        "memos/b.md" to SyncConflictResolutionChoice.KEEP_REMOTE,
                    ),
                ),
            )

            result shouldBe RemoteSyncConflictDialogUseCase.DialogResolveResult.Resolved
            memos.refreshCount shouldBe 1
            repo.originals shouldBe listOf(mapOf("memos/a.md" to "L", "memos/b.md" to "L2"))
            repo.lastResolveExpectedRevision shouldBe 3
            repo.lastResolutions shouldBe
                listOf(
                    RemoteSyncConflictResolution(
                        path = "memos/a.md",
                        kind = RemoteSyncConflictResolution.KIND_KEEP_LOCAL,
                    ),
                    RemoteSyncConflictResolution(
                        path = "memos/b.md",
                        kind = RemoteSyncConflictResolution.KIND_KEEP_REMOTE,
                    ),
                )
        }

        test("a partial resolution keeps remaining files in review without refreshing") {
            val remainingPath = openMarkdown("memos/b.md")
            val repo =
                FakeRemoteSyncCenterRepository(
                    backend = RemoteSyncBackendLabel.S3,
                    pages =
                    listOf(
                        page(
                            revision = 2,
                            items = listOf(openMarkdown("memos/a.md"), remainingPath),
                        ),
                    ),
                    markdownBodies =
                    mapOf(
                        "memos/a.md" to ("alpha" to "alpha\ngamma"),
                        "memos/b.md" to ("start\nlocal only\nend" to "start\nremote only\nend"),
                    ),
                    postResolvePages =
                    listOf(
                        page(revision = 3, items = listOf(remainingPath)),
                    ),
                )
            val memos = RecordingWorkspace()
            val useCase = RemoteSyncConflictDialogUseCase(repo, memos, repo.backups)
            val session = useCase.loadOpenSession("/ws").shouldNotBeNull()

            val result = useCase.resolve(
                session = session,
                resolution =
                SyncConflictResolution(
                    mapOf(
                        "memos/a.md" to SyncConflictResolutionChoice.KEEP_REMOTE,
                        "memos/b.md" to SyncConflictResolutionChoice.SKIP_FOR_NOW,
                    ),
                ),
            )

            val pending = result.shouldBeInstanceOf<RemoteSyncConflictDialogUseCase.DialogResolveResult.Pending>()
            pending.session.conflictSet.files.map { it.relativePath } shouldBe listOf("memos/b.md")
            pending.session.conflictRevision shouldBe 3
            repo.originals shouldBe listOf(mapOf("memos/a.md" to "alpha"))
            memos.refreshCount shouldBe 0
            repo.lastResolutions!!.any { it.kind == RemoteSyncConflictResolution.KIND_SKIP_FOR_NOW } shouldBe true
        }

        test("MERGE_TEXT submits merged_body with merged content") {
            val repo =
                FakeRemoteSyncCenterRepository(
                    backend = RemoteSyncBackendLabel.S3,
                    pages =
                    listOf(
                        page(
                            revision = 1,
                            items = listOf(openMarkdown("memos/m.md")),
                        ),
                    ),
                    markdownBodies =
                    mapOf(
                        // Mergeable anchor insertion; merged bytes come from the owner suggestion.
                        "memos/m.md" to ("start\nlocal\nmiddle\nend" to "start\nmiddle\nremote\nend"),
                    ),
                    suggestions =
                    mapOf(
                        "memos/m.md" to
                            SyncMergeSuggestion(
                                suggested = SyncMergeChoice.MERGE_TEXT,
                                safe = SyncMergeChoice.MERGE_TEXT,
                                mergedText = "start\nlocal\nmiddle\nremote\nend",
                            ),
                    ),
                    postResolvePages = listOf(page(revision = 2, items = emptyList())),
                )
            val useCase = RemoteSyncConflictDialogUseCase(repo, RecordingWorkspace(), repo.backups)
            val session = useCase.loadOpenSession("/ws").shouldNotBeNull()

            useCase.resolve(
                session = session,
                resolution =
                SyncConflictResolution(
                    mapOf("memos/m.md" to SyncConflictResolutionChoice.MERGE_TEXT),
                ),
            )

            val submitted = repo.lastResolutions!!.single()
            submitted.path shouldBe "memos/m.md"
            submitted.kind shouldBe RemoteSyncConflictResolution.KIND_MERGED_BODY
            submitted.mergedBody shouldBe "start\nlocal\nmiddle\nremote\nend"
        }
    }
}

private fun openMarkdown(path: String): RemoteSyncConflictPath = RemoteSyncConflictPath(
    path = path,
    kind = "markdown",
    localDigest = "l",
    remoteDigest = "r",
    baselineDigest = "b",
    remoteTokenPresent = true,
    localArtifactRef = "art-l",
    remoteArtifactRef = "art-r",
    baselineArtifactRef = "art-b",
    status = RemoteSyncConflictPathStatus.Open,
)

private fun openBinary(path: String): RemoteSyncConflictPath = RemoteSyncConflictPath(
    path = path,
    kind = "binary",
    localDigest = "l",
    remoteDigest = "r",
    baselineDigest = "b",
    remoteTokenPresent = true,
    localArtifactRef = null,
    remoteArtifactRef = null,
    status = RemoteSyncConflictPathStatus.Open,
)

private fun resolvedMarkdown(path: String): RemoteSyncConflictPath =
    openMarkdown(path).copy(status = RemoteSyncConflictPathStatus.ResolvedKeepLocal)

private fun page(
    revision: Long,
    items: List<RemoteSyncConflictPath>,
    nextCursor: Int? = null,
): RemoteSyncConflictPage = RemoteSyncConflictPage(
    session = RemoteSyncConflictSessionState.Present,
    sessionId = "sess-1",
    conflictRevision = revision,
    items = items,
    nextCursor = nextCursor,
)

private class RecordingWorkspace : WorkspaceStateResolver {
    var refreshCount: Int = 0
        private set

    override suspend fun refreshMemos() {
        refreshCount += 1
    }
}

private class FakeRemoteSyncCenterRepository(
    private val backend: RemoteSyncBackendLabel = RemoteSyncBackendLabel.None,
    private val pages: List<RemoteSyncConflictPage> = emptyList(),
    private val postResolvePages: List<RemoteSyncConflictPage>? = null,
    private val markdownBodies: Map<String, Pair<String?, String?>> = emptyMap(),
    private val suggestions: Map<String, SyncMergeSuggestion> = emptyMap(),
) : RemoteSyncCenterRepository {
    val originals = mutableListOf<Map<String, String>>()
    val backups = SyncConflictBackupRepository { originals += it }

    var lastResolveExpectedRevision: Long? = null
        private set
    var lastResolutions: List<RemoteSyncConflictResolution>? = null
        private set

    private var listPhase: ListPhase = ListPhase.Initial

    override suspend fun overview(workspaceRoot: String): RemoteSyncOverview = RemoteSyncOverview(
        session = RemoteSyncSessionProgress(RemoteSyncSessionPhase.ConflictOpen, 0, null, false),
        backend = backend,
        attentionCount = pages.firstOrNull()?.items?.count { it.status == RemoteSyncConflictPathStatus.Open } ?: 0,
        lastVerifiedAtEpochMillis = null,
        schedulePolicyLabel = null,
    )

    override suspend fun requestCancel(workspaceRoot: String): RemoteSyncSessionProgress =
        overview(workspaceRoot).session

    override fun listConflicts(workspaceRoot: String, cursor: Int, limit: Int): RemoteSyncConflictPage {
        val source =
            when (listPhase) {
                ListPhase.Initial -> pages
                ListPhase.PostResolve -> postResolvePages ?: pages
            }
        if (source.isNotEmpty()) {
            if (cursor == 0) return source.first()
            return source.zipWithNext().single { (previous, _) -> previous.nextCursor == cursor }.second
        }
        return RemoteSyncConflictPage(
            session = RemoteSyncConflictSessionState.Absent,
            sessionId = "",
            conflictRevision = 0,
            items = emptyList(),
            nextCursor = null,
        )
    }

    override fun resolveConflicts(
        workspaceRoot: String,
        expectedRevision: Long,
        resolutions: List<RemoteSyncConflictResolution>,
    ): RemoteSyncConflictResolveResult {
        lastResolveExpectedRevision = expectedRevision
        lastResolutions = resolutions
        listPhase = ListPhase.PostResolve
        return RemoteSyncConflictResolveResult(
            sessionId = "sess-1",
            conflictRevision = expectedRevision + 1,
            appliedPaths = resolutions.map { it.path },
        )
    }

    override fun markdownConflictFacts(
        workspaceRoot: String,
        path: RemoteSyncConflictPath,
        mergedDraft: String?,
    ): RemoteSyncMarkdownConflictFacts {
        val bodies = markdownBodies[path.path]
        return RemoteSyncMarkdownConflictFacts(
            path = path.path,
            baseDigest = path.baselineDigest,
            localDigest = path.localDigest,
            remoteDigest = path.remoteDigest,
            baseBody = null,
            localBody = bodies?.first,
            remoteBody = bodies?.second,
            mergedDraft = mergedDraft,
            suggestion = suggestions[path.path],
        )
    }

    override fun binaryConflictFacts(
        workspaceRoot: String,
        path: RemoteSyncConflictPath,
    ): RemoteSyncBinaryConflictFacts = RemoteSyncBinaryConflictFacts(
        path = path.path,
        mimeType = null,
        sizeBytes = null,
        localDigest = path.localDigest,
        remoteDigest = path.remoteDigest,
        baselineDigest = path.baselineDigest,
        sourceLabel = "test",
    )

    private enum class ListPhase {
        Initial,
        PostResolve,
    }
}
