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
    fun resolve(relativePath: String): StorageLocation? = resolveWith(relativePath, documents)

    fun resolveBatch(relativePaths: Collection<String>): Map<String, StorageLocation?> {
        if (relativePaths.isEmpty()) return emptyMap()
        val distinct = relativePaths.distinct()
        val mount = workspaceMount()
        val byRoot = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val result = LinkedHashMap<String, StorageLocation?>(distinct.size)
        for (relativePath in distinct) {
            val target = resolveTarget(mount, relativePath)
            if (target == null) {
                result[relativePath] = null
            } else {
                val (root, path) = target
                if (!root.startsWith("content:", ignoreCase = true)) {
                    result[relativePath] = File(root, path).takeIf(File::isFile)?.let { file ->
                        StorageLocation(file.toPath().toUri().toASCIIString())
                    }
                } else {
                    byRoot.getOrPut(root) { ArrayList() }.add(relativePath to path)
                }
            }
        }
        for ((root, entries) in byRoot) {
            val treeUri = root.toAndroidUri()
            documents.withReadBatch(root) { leased ->
                for ((relativePath, path) in entries) {
                    val snapshot = leased
                        .stat(root, WorkspaceTarget.Relative(path), SnapshotDigestMode.METADATA_ONLY)
                        ?.takeIf { it.kind == DocumentKind.FILE }
                    result[relativePath] = snapshot?.let {
                        StorageLocation(buildTreeDocumentUri(root, treeUri, it.documentId).toString())
                    }
                }
            }
        }
        return result
    }

    private fun resolveWith(relativePath: String, gateway: PlatformDocumentsGateway): StorageLocation? {
        val (root, path) = resolveTarget(workspaceMount(), relativePath) ?: return null
        if (!root.startsWith("content:", ignoreCase = true)) {
            return File(root, path).takeIf(File::isFile)?.let { file ->
                StorageLocation(file.toPath().toUri().toASCIIString())
            }
        }
        val snapshot = gateway.stat(root, WorkspaceTarget.Relative(path), SnapshotDigestMode.METADATA_ONLY)
            ?.takeIf { it.kind == DocumentKind.FILE } ?: return null
        return StorageLocation(
            buildTreeDocumentUri(root, root.toAndroidUri(), snapshot.documentId).toString(),
        )
    }

    private fun resolveTarget(mount: WorkspaceMount, relativePath: String): Pair<String, String>? {
        require(isValidWorkspacePath(relativePath)) { "Invalid committed media path" }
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
        return root to path
    }
}
