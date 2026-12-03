package com.lomo.data.source

import com.lomo.data.engine.PlatformDocumentSnapshot
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.SnapshotDigestMode
import com.lomo.data.engine.buildTreeDocumentUri
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/** Uses the same selected-document root as the session's SAF read/write capability. */
internal class SafMediaStorageBackendDelegate(
    private val documentAccess: SafDocumentAccess,
    private val classifier: AttachmentNameClassifier = NativeAttachmentNameClassifier,
    private val documents: PlatformDocumentsGateway,
) : MediaStorageBackend {

    override suspend fun visitImageFiles(root: MediaInventoryRoot, visit: (String, String) -> Unit) = withContext(
        documentAccess.ioDispatcher,
    ) {
        val tree = documentAccess.treeUri.toString()
        val start = when (root) {
            MediaInventoryRoot.SelectedDirectory -> WorkspaceTarget.Root
            MediaInventoryRoot.WorkspaceMedia -> WorkspaceTarget.Relative("media")
        }
        val images = ImageEntrySelector<PlatformDocumentSnapshot>(
            classifier,
            { entry -> (entry.target as WorkspaceTarget.Relative).path },
        ) { entry ->
            visit((entry.target as WorkspaceTarget.Relative).path, location(entry))
        }
        val coroutineContext = currentCoroutineContext()
        documents.withReadBatch(tree) { batchDocuments ->
            if (root == MediaInventoryRoot.WorkspaceMedia &&
                batchDocuments.stat(tree, start, SnapshotDigestMode.METADATA_ONLY)?.kind != DocumentKind.DIRECTORY
            ) {
                return@withReadBatch
            }
            val directories = ArrayDeque<WorkspaceTarget>().apply { add(start) }
            while (directories.isNotEmpty()) {
                coroutineContext.ensureActive()
                val target = directories.removeFirst()
                var cursor: String? = null
                do {
                    val page = batchDocuments.listChildren(tree, target, cursor, MEDIA_PAGE_SIZE)
                    if (page.incomplete) throw IOException("Provider could not enumerate image directory: $target")
                    coroutineContext.ensureActive()
                    for (entry in page.items) {
                        val path = (entry.target as WorkspaceTarget.Relative).path
                        when (entry.kind) {
                            DocumentKind.DIRECTORY -> if (path.substringAfterLast('/') !in MEDIA_PRIVATE_LANES) {
                                directories.add(entry.target)
                            }

                            DocumentKind.FILE -> images.offer(entry)
                        }
                    }
                    cursor = page.nextCursor
                } while (cursor != null)
            }
        }
        images.finish()
    }

    override suspend fun getImageLocation(filename: String): String? = withContext(documentAccess.ioDispatcher) {
        val snapshot = documents.stat(
            documentAccess.treeUri.toString(),
            WorkspaceTarget.Relative(filename),
            SnapshotDigestMode.METADATA_ONLY,
        )
        snapshot?.takeIf { it.kind == DocumentKind.FILE }?.let(::location)
    }

    private fun location(snapshot: PlatformDocumentSnapshot): String =
        buildTreeDocumentUri(documentAccess.treeUri.toString(), documentAccess.treeUri, snapshot.documentId).toString()

    private companion object {
        const val MEDIA_PAGE_SIZE = 256u
        val MEDIA_PRIVATE_LANES =
            setOf(".git", ".lomo", ".lomo-media-stage", ".lomo-media-trash", ".lomo-media-delete-intents")
    }
}
