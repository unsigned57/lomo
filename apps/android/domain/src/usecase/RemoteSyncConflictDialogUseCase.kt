package com.lomo.domain.usecase

import com.lomo.domain.model.RemoteSyncBackendLabel
import com.lomo.domain.model.RemoteSyncConflictPage
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncConflictPathStatus
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.SyncBackendType
import com.lomo.domain.model.SyncConflictFile
import com.lomo.domain.model.SyncConflictResolution
import com.lomo.domain.model.SyncConflictResolutionChoice
import com.lomo.domain.model.SyncConflictSet
import com.lomo.domain.repository.RemoteSyncCenterRepository
import com.lomo.domain.repository.SyncConflictBackupRepository
import com.lomo.domain.repository.WorkspaceStateResolver

/** Builds the conflict dialog from the same versioned pages used by Sync Center. */
class RemoteSyncConflictDialogUseCase(
    private val remoteSyncCenterRepository: RemoteSyncCenterRepository,
    private val memoRepository: WorkspaceStateResolver,
    private val backups: SyncConflictBackupRepository,
    private val nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) {
    data class OpenSession(
        val workspaceRoot: String,
        val conflictSet: SyncConflictSet,
        val conflictRevision: Long,
        val sessionId: String,
    )

    /**
     * Load open remote conflicts for [workspaceRoot] into dialog-shaped [SyncConflictSet].
     *
     * Returns null when the workspace is blank or there are no open conflict paths.
     * Pages are walked until [nextCursor] is exhausted so the dialog sees the full open set
     * (large sets remain a known residual vs Sync Center pagination).
     */
    suspend fun loadOpenSession(workspaceRoot: String): OpenSession? {
        val root = workspaceRoot.trim()
        if (root.isEmpty()) {
            return null
        }
        val backend = remoteSyncCenterRepository.overview(root).backend.toSyncBackendType()
        val conflicts = walkOpenConflictPages(root)
        if (conflicts.items.isEmpty()) {
            return null
        }
        val files =
            conflicts.items.map { path ->
                path.toSyncConflictFile(workspaceRoot = root, repository = remoteSyncCenterRepository)
            }
        return OpenSession(
            workspaceRoot = root,
            conflictSet =
            SyncConflictSet(
                source = backend,
                files = files,
                timestamp = nowEpochMillis(),
            ),
            conflictRevision = conflicts.conflictRevision,
            sessionId = conflicts.sessionId,
        )
    }

    private fun walkOpenConflictPages(root: String): RemoteSyncConflictPage {
        val open = linkedMapOf<String, RemoteSyncConflictPath>()
        var page = remoteSyncCenterRepository.conflictPage(root)
        while (true) {
            for (file in page.items) {
                if (file.status == RemoteSyncConflictPathStatus.Open) open.putIfAbsent(file.path, file)
            }
            if (page.nextCursor == null) return page.copy(items = open.values.toList())
            // behavior-contract: loop-io-ok: Rust exposes bounded pages with a versioned continuation.
            page = remoteSyncCenterRepository.conflictPage(root, page)
        }
    }

    sealed interface DialogResolveResult {
        data object Resolved : DialogResolveResult

        data class Pending(val session: OpenSession) : DialogResolveResult
    }

    /**
     * Apply dialog choices through Rust expected-revision resolve, then re-list open paths.
     *
     * Pending returns remaining open files only (SkipForNow is durable Rust status, not re-shown
     * as Open). Refresh memo rows once the last open file has been resolved.
     */
    suspend fun resolve(session: OpenSession, resolution: SyncConflictResolution): DialogResolveResult {
        val originals = linkedMapOf<String, String>()
        val resolutions =
            session.conflictSet.files.mapNotNull { file ->
                val choice = resolution.perFileChoices[file.relativePath] ?: return@mapNotNull null
                if (choice != SyncConflictResolutionChoice.SKIP_FOR_NOW && file.localContent != null) {
                    originals[file.relativePath] = file.localContent
                }
                choice.toRemoteResolution(file)
            }
        if (resolutions.isEmpty()) {
            return DialogResolveResult.Pending(session)
        }
        if (originals.isNotEmpty()) backups.backupFiles(originals)
        remoteSyncCenterRepository.resolveConflicts(
            workspaceRoot = session.workspaceRoot,
            expectedRevision = session.conflictRevision,
            resolutions = resolutions,
        )
        val remaining = loadOpenSession(session.workspaceRoot)
        if (remaining != null) return DialogResolveResult.Pending(remaining)
        memoRepository.refreshMemos()
        return DialogResolveResult.Resolved
    }
}

internal fun RemoteSyncBackendLabel.toSyncBackendType(): SyncBackendType = when (this) {
    RemoteSyncBackendLabel.None -> SyncBackendType.NONE
    RemoteSyncBackendLabel.Git -> SyncBackendType.GIT
    RemoteSyncBackendLabel.WebDav -> SyncBackendType.WEBDAV
    RemoteSyncBackendLabel.S3 -> SyncBackendType.S3
    RemoteSyncBackendLabel.Unknown -> SyncBackendType.UNKNOWN
}

internal fun RemoteSyncConflictPath.toSyncConflictFile(
    workspaceRoot: String,
    repository: RemoteSyncCenterRepository,
): SyncConflictFile {
    if (isBinary) {
        return SyncConflictFile(
            relativePath = path,
            localContent = null,
            remoteContent = null,
            isBinary = true,
        )
    }
    val facts =
        repository.markdownConflictFacts(
            workspaceRoot = workspaceRoot,
            path = this,
            mergedDraft = null,
        )
    return SyncConflictFile(
        relativePath = path,
        localContent = facts.localBody,
        remoteContent = facts.remoteBody,
        isBinary = false,
        suggestion = facts.suggestion,
    )
}

internal fun SyncConflictResolutionChoice.toRemoteResolution(file: SyncConflictFile): RemoteSyncConflictResolution =
    when (this) {
        SyncConflictResolutionChoice.KEEP_LOCAL ->
            RemoteSyncConflictResolution(
                path = file.relativePath,
                kind = RemoteSyncConflictResolution.KIND_KEEP_LOCAL,
            )

        SyncConflictResolutionChoice.KEEP_REMOTE ->
            RemoteSyncConflictResolution(
                path = file.relativePath,
                kind = RemoteSyncConflictResolution.KIND_KEEP_REMOTE,
            )

        SyncConflictResolutionChoice.SKIP_FOR_NOW ->
            RemoteSyncConflictResolution(
                path = file.relativePath,
                kind = RemoteSyncConflictResolution.KIND_SKIP_FOR_NOW,
            )

        SyncConflictResolutionChoice.MERGE_TEXT -> {
            val merged =
                file.suggestion?.mergedText
                    ?: error("MERGE_TEXT requires mergeable markdown bodies for ${file.relativePath}")
            RemoteSyncConflictResolution(
                path = file.relativePath,
                kind = RemoteSyncConflictResolution.KIND_MERGED_BODY,
                mergedBody = merged,
            )
        }
    }
