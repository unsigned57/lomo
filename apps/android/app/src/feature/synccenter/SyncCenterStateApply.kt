package com.lomo.app.feature.synccenter

import com.lomo.app.feature.synccenter.SyncCenterLoadState.Ready
import com.lomo.domain.model.RemoteSyncConflictPage
import com.lomo.domain.model.RemoteSyncConflictPathStatus
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.RemoteSyncConflictResolveResult
import kotlinx.collections.immutable.minus
import kotlinx.collections.immutable.toImmutableList

internal fun Ready.append(page: RemoteSyncConflictPage): Ready {
    val items = (conflictPage.items + page.items).distinctBy { it.path }.toImmutableList()
    return copy(conflictPage = page.copy(items = items), lastError = null)
}

internal fun Ready.resolved(result: RemoteSyncConflictResolveResult): Ready {
    val applied = result.appliedPaths.toSet()
    val remaining = conflictPage.items.filterNot { it.path in applied }.toImmutableList()
    val selected = selectedPath?.takeUnless { it in applied }
    val closed = conflictPage.items.count { it.path in applied && it.status == RemoteSyncConflictPathStatus.Open }
    val knownOpen = remaining.count { it.status == RemoteSyncConflictPathStatus.Open }
    val totalOpen = if (conflictPage.nextCursor == null) {
        knownOpen
    } else {
        maxOf(
            knownOpen,
            overview.attentionCount - closed,
        )
    }
    return copy(
        overview = overview.copy(attentionCount = totalOpen),
        conflictPage = conflictPage.copy(
            sessionId = result.sessionId,
            conflictRevision = result.conflictRevision,
            items = remaining,
        ),
        selectedPath = selected,
        perPathResolutionKind = perPathResolutionKind - applied,
        mergedDrafts = mergedDrafts - applied,
        markdownDetailByPath = markdownDetailByPath - applied,
        binaryDetailByPath = binaryDetailByPath - applied,
        isLoadingDetail = selected != null && isLoadingDetail,
        isResolving = false,
        lastError = null,
    )
}

internal fun SyncCenterUiState.resized(expanded: Boolean): SyncCenterUiState {
    val hasSelection = (load as? Ready)?.selectedPath != null
    return copy(
        isListDetail = expanded,
        pane = when {
            expanded && pane == SyncCenterPane.ConflictDetail -> SyncCenterPane.Conflicts
            !expanded && pane == SyncCenterPane.Conflicts && hasSelection -> SyncCenterPane.ConflictDetail
            else -> pane
        },
    )
}

internal fun Ready.choose(path: String, kind: String): Ready {
    if (isResolving || selectedPath != path) return this
    val merging = kind == RemoteSyncConflictResolution.KIND_MERGED_BODY
    return copy(
        perPathResolutionKind = perPathResolutionKind.putting(path, kind),
        mergedDrafts = if (merging) mergedDrafts else mergedDrafts.removing(path),
        lastError = null,
    )
}

internal fun Ready.edit(path: String, draft: String): Ready {
    if (isResolving || selectedPath != path) return this
    val kind = perPathResolutionKind[path] ?: RemoteSyncConflictResolution.KIND_MERGED_BODY
    return copy(
        mergedDrafts = mergedDrafts.putting(path, draft),
        perPathResolutionKind = perPathResolutionKind.putting(path, kind),
    )
}
