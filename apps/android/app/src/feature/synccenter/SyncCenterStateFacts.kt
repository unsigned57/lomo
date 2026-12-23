package com.lomo.app.feature.synccenter

import com.lomo.domain.model.RemoteSyncBinaryConflictFacts
import com.lomo.domain.model.RemoteSyncConflictPath
import com.lomo.domain.model.RemoteSyncConflictResolution
import com.lomo.domain.model.RemoteSyncMarkdownConflictFacts

internal fun markdownFactsFromState(
    ready: SyncCenterLoadState.Ready,
    path: RemoteSyncConflictPath,
): RemoteSyncMarkdownConflictFacts {
    require(path.isMarkdown)
    val loaded = ready.markdownDetailByPath[path.path]
    val draft = ready.mergedDrafts[path.path]
    return loaded?.copy(mergedDraft = draft) ?: RemoteSyncMarkdownConflictFacts(
        path = path.path,
        baseDigest = path.baselineDigest,
        localDigest = path.localDigest,
        remoteDigest = path.remoteDigest,
        mergedDraft = draft,
    )
}

internal fun binaryFactsFromState(
    ready: SyncCenterLoadState.Ready,
    path: RemoteSyncConflictPath,
): RemoteSyncBinaryConflictFacts {
    require(path.isBinary)
    return ready.binaryDetailByPath[path.path] ?: RemoteSyncBinaryConflictFacts(
        path = path.path,
        mimeType = null,
        sizeBytes = null,
        localDigest = path.localDigest,
        remoteDigest = path.remoteDigest,
        baselineDigest = path.baselineDigest,
        sourceLabel = "remote_sync",
    )
}

internal fun buildResolutions(ready: SyncCenterLoadState.Ready): List<RemoteSyncConflictResolution> =
    ready.perPathResolutionKind.mapNotNull { (path, kind) ->
        when (kind) {
            RemoteSyncConflictResolution.KIND_MERGED_BODY -> {
                val body = ready.mergedDrafts[path]
                if (body.isNullOrEmpty()) {
                    null
                } else {
                    RemoteSyncConflictResolution(path = path, kind = kind, mergedBody = body)
                }
            }

            RemoteSyncConflictResolution.KIND_KEEP_LOCAL,
            RemoteSyncConflictResolution.KIND_KEEP_REMOTE,
            RemoteSyncConflictResolution.KIND_SKIP_FOR_NOW,
            -> RemoteSyncConflictResolution(path = path, kind = kind, mergedBody = null)

            else -> null
        }
    }
