package com.lomo.data.media

import androidx.core.net.toUri
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.SnapshotDigestMode
import com.lomo.data.engine.buildTreeDocumentUri
import com.lomo.data.engine.isValidWorkspacePath
import com.lomo.data.source.MediaInventoryRoot
import com.lomo.data.util.runNonFatalCatching
import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.WorkspaceMount
import com.lomo.domain.repository.MediaSourceResolver
import com.lomo.domain.usecase.DispatcherProvider
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.nio.file.Files

/** Media lifecycle lanes enumerated out of attachment claims, mirroring the
 * workspace owner (`.lomo-media-stage` / `-trash` / `-delete-intents`). */
private val MEDIA_LIFECYCLE_LANE_NAMES =
    setOf(".lomo-media-stage", ".lomo-media-trash", ".lomo-media-delete-intents")

private const val PATH_SEPARATOR = '/'

internal class WorkspaceMediaResolver(
    private val workspaceMount: () -> WorkspaceMount,
    private val documents: PlatformDocumentsGateway,
    private val dispatcherProvider: DispatcherProvider = DispatcherProvider.Default,
) : MediaSourceResolver {
    override suspend fun resolve(source: String, kind: MediaClass): String? {
        val relative = source.removePrefix("./")
        if (!isValidWorkspacePath(relative)) return null
        val mount = workspaceMount()
        val selected = when (kind) {
            MediaClass.AUDIO -> mount.attachments.recordings
            MediaClass.IMAGE, MediaClass.VIDEO, MediaClass.FILE -> mount.attachments.images
        } ?: return null
        val resolved = withContext(dispatcherProvider.io) {
            when {
                mount.attachments.yearly -> {
                    if (!MediaInventoryRoot.WorkspaceMedia.includes(relative, false)) return@withContext null
                    resolveUnderBase(selected.raw, relative)
                }

                PATH_SEPARATOR !in relative -> resolveBareSource(relative, selected.raw)

                selected == mount.location -> resolveUnderBase(selected.raw, relative)

                else -> {
                    val prefix = if (kind == MediaClass.AUDIO) "voice/" else "images/"
                    resolveUnderBase(selected.raw, relative.removePrefix(prefix))
                }
            }
        }
        val installed = workspaceMount()
        return resolved.takeIf {
            installed.authority?.generation == mount.authority?.generation &&
                installed.location == mount.location && installed.attachments == mount.attachments
        }
    }

    private fun resolveBareSource(source: String, base: String): String? {
        val claims = LinkedHashSet<String>()
        collectMediaClaims(base, source, claims)
        return when (claims.size) {
            1 -> claims.single()

            0 -> null

            else -> {
                Timber.e("Ambiguous media attachment basename=%s claims=%s", source, claims)
                null
            }
        }
    }

    /** Files named [name] at any depth under [rootDir], lifecycle lanes excluded. */
    private fun collectDescendantClaims(rootDir: File, name: String, out: MutableSet<String>) {
        if (!rootDir.isDirectory) return
        rootDir
            .walkTopDown()
            .onEnter { entry ->
                !Files.isSymbolicLink(entry.toPath()) && (entry == rootDir || entry.name !in MEDIA_LIFECYCLE_LANE_NAMES)
            }
            .onFail { _, failure -> throw failure }
            .filter { entry -> entry.isFile && entry.name == name && !Files.isSymbolicLink(entry.toPath()) }
            .forEach { entry -> out += entry.absolutePath }
    }

    /**
     * The configured media base is itself one managed attachment root, so a bare
     * name claims it at any depth; SAF trees verify only the root claim
     * (enumeration is not available here).
     */
    private fun collectMediaClaims(baseDir: String, name: String, out: MutableSet<String>) {
        val fileBase = usableFileBase(baseDir)
        if (fileBase != null) {
            collectDescendantClaims(fileBase, name, out)
        } else {
            resolveSafUri(baseDir = baseDir, uri = name)?.let(out::add)
        }
    }

    private fun resolveUnderBase(baseDir: String, source: String): String? = if (baseDir.startsWith("content://")) {
        resolveSafUri(baseDir = baseDir, uri = source)
    } else {
        val file = File(baseDir, source)
        file.takeIf {
            it.isFile && it.canonicalFile.toPath().startsWith(
                File(baseDir).canonicalFile.toPath(),
            )
        }?.absolutePath
    }

    /** A non-content base reduced to a usable `File` root, else null. */
    private fun usableFileBase(baseDir: String): File? = baseDir
        .takeUnless { it.startsWith("content://") }
        ?.let(::File)

    private fun resolveSafUri(baseDir: String, uri: String): String? = runNonFatalCatching {
        val snapshot = documents.stat(baseDir, WorkspaceTarget.Relative(uri), SnapshotDigestMode.METADATA_ONLY)
        snapshot?.takeIf { it.kind == DocumentKind.FILE }?.let {
            buildTreeDocumentUri(baseDir, baseDir.toUri(), it.documentId).toString()
        }
    }.getOrElse { error ->
        Timber.e(error, "Failed to resolve SAF uri=%s from baseDir=%s", uri, baseDir)
        null
    }
}
