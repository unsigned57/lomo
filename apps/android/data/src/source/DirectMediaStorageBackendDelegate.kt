package com.lomo.data.source

import android.net.Uri
import com.lomo.domain.usecase.DefaultDispatcherProvider
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal class DirectMediaStorageBackendDelegate(
    private val rootDir: File,
    dispatcherProvider: DispatcherProvider = DefaultDispatcherProvider(),
    private val classifier: AttachmentNameClassifier = NativeAttachmentNameClassifier,
) : MediaStorageBackend {
    private val mediaDispatcher: CoroutineDispatcher = dispatcherProvider.io

    override suspend fun visitImageFiles(root: MediaInventoryRoot, visit: (String, String) -> Unit) =
        directVisitImageFiles(rootDir, root, mediaDispatcher, classifier, visit)

    override suspend fun getImageLocation(filename: String): String? =
        directGetImageLocation(rootDir, filename, mediaDispatcher)
}

private suspend fun directVisitImageFiles(
    rootDir: File,
    inventoryRoot: MediaInventoryRoot,
    dispatcher: CoroutineDispatcher,
    classifier: AttachmentNameClassifier,
    visit: (String, String) -> Unit,
) = withContext(dispatcher) {
    val root = rootDir.toPath()
    val start = when (inventoryRoot) {
        MediaInventoryRoot.SelectedDirectory -> root
        MediaInventoryRoot.WorkspaceMedia -> root.resolve("media")
    }
    if (!Files.isDirectory(start, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        if (inventoryRoot == MediaInventoryRoot.WorkspaceMedia) return@withContext
        throw IOException("Image directory is unavailable: $start")
    }
    val scope = this
    val images = ImageEntrySelector<Path>(classifier, { it.fileName.toString() }) { file ->
        visit(root.relativize(file).toString().replace(File.separatorChar, '/'), file.toUri().toASCIIString())
    }
    Files.walkFileTree(
        start,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                scope.ensureActive()
                return if (dir != start && dir.fileName.toString() in MEDIA_PRIVATE_DIRECTORIES) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                scope.ensureActive()
                if (attrs.isRegularFile) images.offer(file)
                return FileVisitResult.CONTINUE
            }
        },
    )
    images.finish()
}

private val MEDIA_PRIVATE_DIRECTORIES =
    setOf(".git", ".lomo", ".lomo-media-stage", ".lomo-media-trash", ".lomo-media-delete-intents")

private suspend fun directGetImageLocation(rootDir: File, filename: String, dispatcher: CoroutineDispatcher): String? =
    withContext(dispatcher) {
        val file = File(rootDir, filename)
        if (file.exists() && file.isFile && isImageAttachmentFileName(file.name)) {
            Uri.fromFile(file).toString()
        } else {
            null
        }
    }
