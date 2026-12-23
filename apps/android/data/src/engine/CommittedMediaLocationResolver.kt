package com.lomo.data.engine

import com.lomo.data.source.MediaInventoryRoot
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceMount
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import java.io.File

/** Resolves a commit's exact workspace path to the location witnessed by its storage provider. */
internal class CommittedMediaLocationResolver(
    private val workspaceMount: () -> WorkspaceMount,
    private val documents: PlatformDocumentsGateway,
) {
    fun resolve(relativePath: String): StorageLocation? {
        require(isValidWorkspacePath(relativePath)) { "Invalid committed media path" }
        val mount = workspaceMount()
        val selected = when {
            mount.attachments.yearly ->
                mount.location?.takeIf { MediaInventoryRoot.WorkspaceMedia.includes(relativePath, false) }

            relativePath.startsWith("images/") -> mount.attachments.images

            relativePath.startsWith("voice/") -> mount.attachments.recordings

            else -> null
        } ?: return null
        val root = selected.raw
        val path = if (mount.location?.let { storageDirectoryIdentity(it.raw) } == storageDirectoryIdentity(root)) {
            relativePath
        } else {
            relativePath.substringAfter('/')
        }
        if (!root.startsWith("content:", ignoreCase = true)) {
            return File(root, path).takeIf(File::isFile)?.let { file ->
                StorageLocation(file.toPath().toUri().toASCIIString())
            }
        }
        val snapshot = documents.stat(root, WorkspaceTarget.Relative(path), SnapshotDigestMode.METADATA_ONLY)
            ?.takeIf { it.kind == DocumentKind.FILE } ?: return null
        return StorageLocation(
            buildTreeDocumentUri(root, root.toAndroidUri(), snapshot.documentId).toString(),
        )
    }
}
