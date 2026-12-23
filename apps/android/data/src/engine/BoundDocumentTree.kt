package com.lomo.data.engine

import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode

internal const val MAX_METADATA_PAGE_SIZE = 512u

internal fun RootCapabilityGrant.openTree(
    documents: PlatformDocumentsGateway,
    directDocuments: DirectRootDocumentsGateway,
): BoundDocumentTree = when (this) {
    is SafCapabilityGrant -> SafBoundDocumentTree(documents, treeUri)
    is DirectCapabilityGrant -> DirectBoundDocumentTree(directDocuments, this)
}

internal fun BoundDocumentTree.children(target: WorkspaceTarget): Sequence<PlatformDocumentSnapshot> = sequence {
    var cursor: String? = null
    do {
        val page = listChildren(target, cursor, MAX_METADATA_PAGE_SIZE)
        if (page.incomplete || (page.nextCursor != null && page.nextCursor == cursor)) {
            throw PlatformActionAccessException(
                category = "storage",
                code = "metadata_enumeration_incomplete",
                diagnostic = "Unable to enumerate the selected directory",
            )
        }
        yieldAll(page.items)
        cursor = page.nextCursor
    } while (cursor != null)
}

internal interface BoundDocumentTree {
    fun stat(target: WorkspaceTarget, digest: SnapshotDigestMode): PlatformDocumentSnapshot?

    fun listChildren(target: WorkspaceTarget, cursor: String?, pageSize: UInt): PlatformMetadataPage

    fun ensureDirectory(path: String): PlatformDocumentSnapshot

    fun openRead(path: String): PlatformReadHandle

    fun <T> readStream(path: String, documentHandle: String?, consume: DocumentStreamReader<T>): T

    fun write(
        path: String,
        source: DocumentPayload,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome

    fun move(source: String, target: String): PlatformDocumentSnapshot

    fun moveTo(source: String, targetTree: BoundDocumentTree, target: String): PlatformDocumentSnapshot

    fun delete(path: String)
}

private class SafBoundDocumentTree(private val documents: PlatformDocumentsGateway, private val treeUri: String) :
    BoundDocumentTree {
    override fun stat(target: WorkspaceTarget, digest: SnapshotDigestMode): PlatformDocumentSnapshot? =
        documents.stat(treeUri, target, digest)

    override fun listChildren(target: WorkspaceTarget, cursor: String?, pageSize: UInt): PlatformMetadataPage =
        documents.listChildren(treeUri, target, cursor, pageSize)

    override fun ensureDirectory(path: String): PlatformDocumentSnapshot = documents.ensureDirectory(treeUri, path)

    override fun openRead(path: String): PlatformReadHandle = documents.openRead(treeUri, path)

    override fun <T> readStream(path: String, documentHandle: String?, consume: DocumentStreamReader<T>): T =
        documents.readStream(treeUri, path, documentHandle, consume)

    override fun write(
        path: String,
        source: DocumentPayload,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = documents.write(treeUri, path, source, mode, mimeType, arbitrate)

    override fun move(source: String, target: String): PlatformDocumentSnapshot =
        documents.move(treeUri, source, target)

    override fun moveTo(source: String, targetTree: BoundDocumentTree, target: String): PlatformDocumentSnapshot {
        if (targetTree !is SafBoundDocumentTree ||
            java.net.URI(treeUri).rawAuthority != java.net.URI(targetTree.treeUri).rawAuthority
        ) {
            throw incompatibleMoveRoots()
        }
        return documents.move(treeUri, source, target, targetTree.treeUri)
    }

    override fun delete(path: String) = documents.delete(treeUri, path)
}

private class DirectBoundDocumentTree(
    private val documents: DirectRootDocumentsGateway,
    private val binding: DirectCapabilityGrant,
) : BoundDocumentTree {
    private val grant: DirectCapabilityGrant
        get() {
            if (binding.directoryAtBind) return binding
            throw PlatformActionAccessException(
                category = "storage",
                code = "media_root_unavailable",
                diagnostic = "The selected attachment directory was unavailable at mount",
                retryDisposition = "after_user_action",
            )
        }

    override fun stat(target: WorkspaceTarget, digest: SnapshotDigestMode): PlatformDocumentSnapshot? =
        documents.stat(grant, target, digest)

    override fun listChildren(target: WorkspaceTarget, cursor: String?, pageSize: UInt): PlatformMetadataPage =
        documents.listChildren(grant, target, cursor, pageSize)

    override fun ensureDirectory(path: String): PlatformDocumentSnapshot = documents.ensureDirectory(grant, path)

    override fun openRead(path: String): PlatformReadHandle = documents.openRead(grant, path)

    override fun <T> readStream(path: String, documentHandle: String?, consume: DocumentStreamReader<T>): T =
        documents.readStream(grant, path, documentHandle, consume)

    override fun write(
        path: String,
        source: DocumentPayload,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = documents.write(grant, path, source, mode, mimeType, arbitrate)

    override fun move(source: String, target: String): PlatformDocumentSnapshot = documents.move(grant, source, target)

    override fun moveTo(source: String, targetTree: BoundDocumentTree, target: String): PlatformDocumentSnapshot {
        if (targetTree !is DirectBoundDocumentTree) throw incompatibleMoveRoots()
        return documents.move(grant, source, target, targetTree.grant)
    }

    override fun delete(path: String) = documents.delete(grant, path)
}

private fun incompatibleMoveRoots() = PlatformActionAccessException(
    category = "validation",
    code = "incompatible_move_roots",
    diagnostic = "Atomic moves require roots served by the same storage backend",
)
