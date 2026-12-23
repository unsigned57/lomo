package com.lomo.data.source

import androidx.core.net.toUri
import com.lomo.data.engine.PlatformDocumentSnapshot
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.buildTreeDocumentUri
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/** Uses the same selected-document root as the session's SAF read/write capability. */
internal suspend fun visitSafImages(
    selection: String,
    root: MediaInventoryRoot,
    documents: PlatformDocumentsGateway,
    dispatcher: CoroutineDispatcher,
    classifier: AttachmentNameClassifier,
    visit: (String, String) -> Unit,
) = withContext(dispatcher) {
    val treeUri = selection.toUri()
    val images = ImageEntrySelector<PlatformDocumentSnapshot>(
        classifier,
        { entry -> (entry.target as WorkspaceTarget.Relative).path },
    ) { entry ->
        val uri = buildTreeDocumentUri(selection, treeUri, entry.documentId)
        visit((entry.target as WorkspaceTarget.Relative).path, uri.toString())
    }
    val coroutineContext = currentCoroutineContext()
    documents.withReadBatch(selection) { batchDocuments ->
        val directories = ArrayDeque<WorkspaceTarget>().apply { add(WorkspaceTarget.Root) }
        while (directories.isNotEmpty()) {
            coroutineContext.ensureActive()
            val target = directories.removeFirst()
            var cursor: String? = null
            do {
                val page = batchDocuments.listChildren(selection, target, cursor, MEDIA_PAGE_SIZE)
                if (page.incomplete) throw IOException("Provider could not enumerate image directory: $target")
                coroutineContext.ensureActive()
                for (entry in page.items) {
                    val path = (entry.target as WorkspaceTarget.Relative).path
                    if (!root.includes(path, entry.kind == DocumentKind.DIRECTORY)) continue
                    when (entry.kind) {
                        DocumentKind.DIRECTORY -> if (path.substringAfterLast('/') !in MEDIA_PRIVATE_DIRECTORIES) {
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

private const val MEDIA_PAGE_SIZE = 256u
