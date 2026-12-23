package com.lomo.data.source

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

internal suspend fun visitDirectImages(
    rootDir: File,
    inventoryRoot: MediaInventoryRoot,
    dispatcher: CoroutineDispatcher,
    classifier: AttachmentNameClassifier,
    visit: (String, String) -> Unit,
) = withContext(dispatcher) {
    val root = rootDir.toPath()
    if (!Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Image directory is unavailable: $root")
    }
    val scope = this
    val images = ImageEntrySelector<Path>(classifier, { it.fileName.toString() }) { file ->
        visit(root.relativize(file).toString().replace(File.separatorChar, '/'), file.toUri().toASCIIString())
    }
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                scope.ensureActive()
                return if (dir != root && (
                        dir.fileName.toString() in MEDIA_PRIVATE_DIRECTORIES ||
                            !inventoryRoot.includes(root.relativize(dir).toString(), directory = true)
                        )
                ) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                scope.ensureActive()
                if (attrs.isRegularFile && inventoryRoot.includes(
                        root.relativize(file).toString(),
                        directory = false,
                    )
                ) {
                    images.offer(file)
                }
                return FileVisitResult.CONTINUE
            }
        },
    )
    images.finish()
}
