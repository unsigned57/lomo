package com.lomo.domain.usecase

import com.lomo.domain.model.RemoteSyncBinaryConflictFacts
import com.lomo.domain.model.RemoteSyncCenterFailure
import com.lomo.domain.model.RemoteSyncConflictPage
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.RemoteSyncConflictResolveResult
import com.lomo.domain.model.RemoteSyncMarkdownConflictFacts
import com.lomo.domain.model.RemoteSyncOverview
import com.lomo.domain.model.RemoteSyncSessionProgress
import com.lomo.domain.repository.RemoteSyncCenterRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The UI can only act on the writable library that produced its current conflict list. */
class RemoteSyncCenterUseCase(
    private val repository: RemoteSyncCenterRepository,
    private val roots: ObserveDirectWorkspaceRootUseCase,
) {
    val sessions: Flow<Session?> = roots.sessions().map { workspace -> workspace?.let(::Session) }

    inner class Session internal constructor(private val workspace: DirectWorkspace) {
        val generation: Long get() = workspace.generation
        val isCurrent: Boolean get() = roots.currentSession() == workspace

        private val root: String
            get() {
                if (!isCurrent) throw CancellationException("Sync workspace changed")
                return workspace.root
            }

        suspend fun overview(): RemoteSyncOverview = repository.overview(root)

        suspend fun cancel(): RemoteSyncSessionProgress = repository.requestCancel(root)

        fun conflicts(after: RemoteSyncConflictPage? = null): RemoteSyncConflictPage =
            repository.conflictPage(root, after)

        fun resolve(revision: Long, resolutions: List<RemoteSyncConflictResolution>): RemoteSyncConflictResolveResult =
            repository.resolveConflicts(root, revision, resolutions)

        fun markdown(path: RemoteSyncConflictPath, draft: String?): RemoteSyncMarkdownConflictFacts =
            repository.markdownConflictFacts(root, path, draft)

        fun binary(path: RemoteSyncConflictPath): RemoteSyncBinaryConflictFacts = repository.binaryConflictFacts(
            root,
            path,
        )
    }
}

private const val PAGE_LIMIT = 100

/** The continuation and the choices made so far are only valid for the same durable session revision. */
internal fun RemoteSyncCenterRepository.conflictPage(
    root: String,
    after: RemoteSyncConflictPage? = null,
): RemoteSyncConflictPage {
    val cursor = if (after == null) 0 else requireNotNull(after.nextCursor)
    val page = listConflicts(root, cursor, PAGE_LIMIT)
    if (after != null && (
            page.session != after.session ||
                page.sessionId != after.sessionId ||
                page.conflictRevision != after.conflictRevision
            )
    ) {
        throw RemoteSyncCenterFailure(
            "conflict",
            "conflict_revision_stale",
            "after_user_action",
            "Conflict session changed during pagination",
        )
    }
    if (page.nextCursor != null && page.nextCursor <= cursor) {
        throw RemoteSyncCenterFailure(
            "conflict",
            "conflict_page_cursor_invalid",
            "never",
            "Conflict cursor did not advance",
        )
    }
    return page
}
