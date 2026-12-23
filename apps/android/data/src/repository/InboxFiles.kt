package com.lomo.data.repository

import com.lomo.data.engine.BoundDocumentTree
import com.lomo.data.engine.DirectRootDocumentsGateway
import com.lomo.data.engine.PlatformDocumentSnapshot
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.RootCapabilityGrant
import com.lomo.data.engine.SnapshotDigestMode
import com.lomo.data.engine.children
import com.lomo.data.engine.isValidWorkspacePath
import com.lomo.data.engine.media.MediaStageRecord
import com.lomo.data.engine.media.PendingMediaStageRegistry
import com.lomo.data.engine.openTree
import com.lomo.data.engine.withEngineFailureConversion
import com.lomo.data.source.isContentStorageUri
import com.lomo.data.sync.SyncConflictSuggestionPort
import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.SyncReviewItem
import com.lomo.domain.model.SyncReviewItemState
import com.lomo.domain.model.markdown.MarkdownAttachment
import com.lomo.domain.model.markdown.localAttachments
import com.lomo.domain.repository.MarkdownWorkspaceRepository
import com.lomo.nativebridge.AttachmentRename
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.remapAttachmentDestinations
import kotlinx.coroutines.CancellationException
import java.io.File
import java.nio.file.Files

internal data class InboxDrop(
    val path: String,
    val item: SyncReviewItem,
    val originalDigest: String?,
    val attachments: Map<String, String>,
)

internal class InboxDirectory(val id: String, val tree: BoundDocumentTree) {
    fun ensureDirectories() {
        for (name in listOf("memo", "images", "voice")) tree.ensureDirectory(name)
    }

    fun deleteIfUnchanged(path: String, digest: String): Boolean {
        val current = tree.stat(WorkspaceTarget.Relative(path), SnapshotDigestMode.CONTENT)
        if (current?.digest != digest) return false
        tree.delete(path)
        return true
    }
}

/** The same grant and document operations serve an initial review, its restart and its approval. */
internal class InboxFiles(
    private val documents: PlatformDocumentsGateway,
    private val direct: DirectRootDocumentsGateway,
    private val cacheDir: File,
    private val renderer: MarkdownWorkspaceRepository,
    private val suggestions: SyncConflictSuggestionPort,
    private val stages: PendingMediaStageRegistry,
) {
    fun open(location: String, create: Boolean): InboxDirectory {
        if (create && !isContentStorageUri(location)) Files.createDirectories(File(location).toPath())
        val grant = RootCapabilityGrant.bind("inbox", location)
        return InboxDirectory(grant.stableWorkspaceId.value, grant.openTree(documents, direct)).also {
            if (create) it.ensureDirectories()
        }
    }

    fun inspect(directory: InboxDirectory): List<InboxDrop> {
        val tree = directory.tree
        return (tree.children(WorkspaceTarget.Root) + tree.children(WorkspaceTarget.Relative("memo")))
            .filter { it.kind == DocumentKind.FILE }
            .map { file ->
                val path = (file.target as WorkspaceTarget.Relative).path
                require(isValidWorkspacePath(path)) { "Invalid inbox entry" }
                path to file
            }
            .filter { (path, _) -> path.endsWith(".md", ignoreCase = true) }
            .sortedBy { it.first }
            .map { (path, file) -> inspectFile(tree, path, file) }
            .toList()
    }

    private fun inspectFile(tree: BoundDocumentTree, path: String, file: PlatformDocumentSnapshot): InboxDrop {
        val owner = "inbox/$path"
        return try {
            val opened = tree.openRead(path)
            val original = opened.bytes.toString(Charsets.UTF_8)
            val staged = stage(tree, owner, original)
            val item = SyncReviewItem(
                relativePath = owner,
                localContent = null,
                incomingContent = staged.markdown,
                isBinary = false,
                incomingLastModified = opened.snapshot.lastModifiedEpochMillis,
                state = if (staged.missing.isEmpty()) {
                    SyncReviewItemState.READY_TO_IMPORT
                } else {
                    SyncReviewItemState.BLOCKED
                },
                message = staged.missing.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Missing attachments: "),
                suggestion = suggestions.suggest(
                    localBody = null,
                    remoteBody = staged.markdown,
                    localLastModifiedMs = null,
                    remoteLastModifiedMs = opened.snapshot.lastModifiedEpochMillis,
                    isBinary = false,
                ),
            )
            InboxDrop(path, item, checkNotNull(opened.snapshot.digest), staged.sources)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val blocked = SyncReviewItem(
                relativePath = owner,
                localContent = null,
                incomingContent = null,
                isBinary = false,
                incomingLastModified = file.lastModifiedEpochMillis,
                state = SyncReviewItemState.BLOCKED,
                message = error.message ?: "Cannot inspect sync inbox file",
            )
            InboxDrop(path, blocked, null, emptyMap())
        }
    }

    private fun stage(tree: BoundDocumentTree, owner: String, original: String): Staged {
        val staged = mutableMapOf<String, MediaStageRecord>()
        val renames = mutableMapOf<String, String>()
        val missing = mutableSetOf<String>()
        for (attachment in renderer.renderMarkdown(original).localAttachments()) {
            val path = attachment.destination.substringBefore('|').substringBefore('#')
                .trim().replace('\\', '/').removePrefix("./")
            require(isValidWorkspacePath(path)) { "Invalid inbox attachment path" }
            val source = attachment.candidates(path).firstOrNull { candidate ->
                val entry = tree.stat(WorkspaceTarget.Relative(candidate), SnapshotDigestMode.METADATA_ONLY)
                entry?.kind == DocumentKind.FILE
            }
            if (source == null) {
                missing += path
            } else {
                val record = staged.getOrPut(source) { stageFile(tree, owner, source) }
                renames[path] = record.suggestedFinalRelativePath
            }
        }
        val markdown = if (renames.isEmpty()) {
            original
        } else {
            val changes = renames.map { (path, target) -> AttachmentRename(path, target) }
            withEngineFailureConversion { remapAttachmentDestinations(original, changes) }
        }
        return Staged(markdown, staged.mapValues { it.value.digest }, missing)
    }

    private fun stageFile(tree: BoundDocumentTree, owner: String, source: String): MediaStageRecord {
        // behavior-contract: blocking-io-ok: withInbox runs this entire scan and staging step on the IO dispatcher.
        val temp = File.createTempFile("lomo-inbox-", null, cacheDir)
        try {
            tree.readStream(source, null) { _, input -> temp.outputStream().use { output -> input.copyTo(output) } }
            val staged = stages.stageIncoming(temp.absolutePath, source.substringAfterLast('/'))
            return stages.recordIncoming(staged, owner)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun MarkdownAttachment.candidates(path: String): List<String> = when {
        '/' in path -> listOf(path)
        mediaClass == MediaClass.AUDIO -> listOf("voice/$path", "recording/$path", path)
        else -> listOf("images/$path", path)
    }

    private data class Staged(val markdown: String, val sources: Map<String, String>, val missing: Set<String>)
}
