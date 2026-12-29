package com.lomo.data.engine

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import com.lomo.domain.model.parseContentUriAuthority
import com.lomo.domain.model.stripContentUriUserId
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** Acquires a leased provider connection for a single SAF operation sequence. */
internal interface SafProviderConnector {
    fun <T> connect(resolver: ContentResolver, tree: Uri, operation: (ContentResolver) -> T): T
}

/**
 * Production [PlatformDocumentsGateway] over [ContentResolver] / DocumentsContract.
 *
 * Tree URI strings come from [CapabilityRegistry]; conversion to [Uri] stays inside this edge.
 * Path walking and listing memos live in [DocumentPathResolver], document observation in
 * [DocumentSnapshotQueries], and create/write/move mechanics in [DocumentWriter]; the gateway
 * itself only orchestrates the public port methods.
 */
internal class ContentResolverPlatformDocumentsGateway(
    private val contentResolver: ContentResolver,
    private val transientRetryDelaysMillis: LongArray = DEFAULT_TRANSIENT_RETRY_DELAYS_MILLIS,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
    private val providerConnector: SafProviderConnector? = null,
    spoolDir: File? = null,
    handleStore: SafDocumentHandleStore = BindableSafDocumentHandleStore(),
) : PlatformDocumentsGateway {
    private val state = SafDocumentState(spoolDir = spoolDir, handleStore = handleStore)
    private val resolverOperations = SafDocumentOperations(contentResolver, state, boundToProvider = false)

    // API 26-28 execute the same operations through ContentResolver; API 29 introduced wrap.
    // Each modern operation owns one connection until all cursors/streams have closed. There
    // is no process-global provider lease to leak, evict under a reader, or reuse after death.
    private fun <T> connected(treeUri: String, operation: (SafDocumentOperations) -> T): T = when {
        providerConnector != null ->
            providerConnector.connect(contentResolver, treeUri.toAndroidUri()) { resolver ->
                operation(SafDocumentOperations(resolver, state, boundToProvider = true))
            }

        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            withDocumentProviderConnection(contentResolver, treeUri.toAndroidUri()) { resolver ->
                operation(SafDocumentOperations(resolver, state, boundToProvider = true))
            }

        else -> operation(resolverOperations)
    }

    /**
     * Retries only read-only provider operations across cold-start SAF provider warmup states
     * (`EXTRA_LOADING`, null provider client, `RemoteException`/`DeadObjectException`, or transient
     * incomplete cursors). Writes/creates/deletes/moves are never retried automatically here.
     */
    private fun <T> connectedReadOnly(treeUri: String, operation: (SafDocumentOperations) -> T): T {
        var attempt = 0
        while (true) {
            try {
                return connected(treeUri, operation)
            } catch (error: Exception) {
                val delayMs = transientRetryDelaysMillis.getOrNull(attempt)
                if (delayMs == null || !error.isTransientSafReadFailure() || Thread.currentThread().isInterrupted) {
                    throw error
                }
                if (delayMs > 0L) {
                    sleepMillis(delayMs)
                }
                attempt += 1
            }
        }
    }

    fun clearCaches(includePersistentHandles: Boolean = false) {
        state.listings.clear(includePersistent = includePersistentHandles)
        state.pages.clear()
    }

    override fun <T> withReadBatch(treeUri: String, read: (PlatformDocumentsGateway) -> T): T = connected(treeUri, read)

    override fun stat(treeUri: String, target: WorkspaceTarget, digest: SnapshotDigestMode) =
        connectedReadOnly(treeUri) { it.stat(treeUri, target, digest) }

    override fun listChildren(treeUri: String, target: WorkspaceTarget, cursor: String?, pageSize: UInt) =
        if (cursor == null) {
            connectedReadOnly(treeUri) { it.listChildren(treeUri, target, null, pageSize) }
        } else {
            state.pages.resume(treeUri, target, cursor, pageSize)
        }

    override fun ensureDirectory(treeUri: String, path: String) =
        connected(treeUri) { it.ensureDirectory(treeUri, path) }

    override fun openRead(treeUri: String, path: String) = connectedReadOnly(treeUri) { it.openRead(treeUri, path) }

    override fun <T> readStream(
        treeUri: String,
        path: String,
        documentHandle: String?,
        consume: DocumentStreamReader<T>,
    ): T = connectedReadOnly(treeUri) { it.readStream(treeUri, path, documentHandle, consume) }

    override fun write(
        treeUri: String,
        path: String,
        source: DocumentPayload,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ) = connected(treeUri) { it.write(treeUri, path, source, mode, mimeType, arbitrate) }

    override fun move(treeUri: String, source: String, target: String, targetTreeUri: String) =
        connected(treeUri) { it.move(treeUri, source, target, targetTreeUri) }

    override fun delete(treeUri: String, path: String) = connected(treeUri) { it.delete(treeUri, path) }

    internal companion object {
        val DEFAULT_TRANSIENT_RETRY_DELAYS_MILLIS = longArrayOf(50L, 150L, 300L)

        val DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
    }
}

private fun Exception.isTransientSafReadFailure(): Boolean = when (this) {
    is PlatformActionAccessException ->
        code == "metadata_enumeration_loading" || code == "metadata_enumeration_incomplete"

    is android.os.RemoteException -> true

    is IOException ->
        message?.startsWith("Document provider is unavailable:") == true

    else -> false
}

private sealed interface InFlightListingResult {
    data class Ready(val documentId: String?) : InFlightListingResult
    data object Aborted : InFlightListingResult
}

private class SafDocumentState(spoolDir: File?, handleStore: SafDocumentHandleStore) {
    val listings = DocumentListingCache(handleStore = handleStore)
    val pages = SafDirectoryPages(spoolDir = spoolDir)
    val twoPassTrees: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()
    val inFlightListings = ConcurrentHashMap<Triple<String, String, String>, CompletableFuture<InFlightListingResult>>()
}

private class SafDocumentOperations(
    private val contentResolver: ContentResolver,
    private val state: SafDocumentState,
    private val boundToProvider: Boolean,
) : PlatformDocumentsGateway {
    private val queries = DocumentSnapshotQueries(contentResolver)
    private val paths = DocumentPathResolver(contentResolver, queries, state.listings, state.inFlightListings)
    private val writer = DocumentWriter(contentResolver, paths, queries, state.twoPassTrees, boundToProvider)

    private fun String.toProviderTreeUri(): Uri =
        if (boundToProvider) stripContentUriUserId(this).toAndroidUri() else toAndroidUri()

    override fun stat(
        treeUri: String,
        target: WorkspaceTarget,
        digest: SnapshotDigestMode,
    ): PlatformDocumentSnapshot? {
        val root = treeUri.toProviderTreeUri()
        return when (target) {
            is WorkspaceTarget.Root -> {
                val docId = selectedSafDocumentId(treeUri, root)
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(root, docId)
                queries.querySnapshot(
                    documentUri = documentUri,
                    target = WorkspaceTarget.Root,
                    documentId = docId,
                    digestMode = digest,
                )
            }

            is WorkspaceTarget.Relative ->
                paths.resolveChain(root, treeUri, target.path).leaf?.let { queries.observe(it, target, digest) }
        }
    }

    override fun listChildren(
        treeUri: String,
        target: WorkspaceTarget,
        cursor: String?,
        pageSize: UInt,
    ): PlatformMetadataPage {
        SafDirectoryPages.requirePageSize(pageSize)
        if (cursor != null) return state.pages.resume(treeUri, target, cursor, pageSize)
        val targetLabel = target.listingLabel()
        val root = treeUri.toProviderTreeUri()
        val parentDocId =
            when (target) {
                is WorkspaceTarget.Root -> selectedSafDocumentId(treeUri, root)

                is WorkspaceTarget.Relative ->
                    paths.resolveVerifiedDirectory(root, treeUri, target.path)
                        ?: throw incompleteDirectory(targetLabel)
            }
        val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(root, parentDocId)
        return contentResolver.withCompleteDirectory(
            childUri,
            ContentResolverPlatformDocumentsGateway.DOCUMENT_PROJECTION,
            targetLabel,
        ) { queryCursor ->
            val indices = DocumentColumnIndices.from(queryCursor)
            val ingestion = paths.listings.beginCompleteListing(treeUri, parentDocId, targetLabel)
            val page = state.pages.begin(
                treeUri,
                target,
                pageSize,
                sequence {
                    while (queryCursor.moveToNext()) {
                        val snapshot = indices.extractChildSnapshot(queryCursor, target)
                            ?: throw incompleteDirectory(targetLabel)
                        val name = checkNotNull(snapshot.displayName)
                        val relPath = (snapshot.target as WorkspaceTarget.Relative).path
                        ingestion.record(
                            SafCachedChild(
                                displayName = name,
                                documentId = snapshot.documentId,
                                relativePath = relPath,
                                sizeBytes = snapshot.length.toLong(),
                                lastModifiedMs = snapshot.lastModifiedEpochMillis,
                            ),
                        )
                        yield(snapshot)
                    }
                },
            )
            // The entire provider observation is complete even when the FFI page is small.
            // Streamed chunks have already landed in L2 saf_doc_cache; commit L1 only when <= 8 MiB.
            ingestion.finish()
            page
        }
    }

    override fun ensureDirectory(treeUri: String, path: String): PlatformDocumentSnapshot =
        writer.ensureDirectory(treeUri, path)

    override fun openRead(treeUri: String, path: String): PlatformReadHandle =
        readStream(treeUri, path, documentHandle = null) { snapshot, input ->
            // behavior-contract: full-load-ok: complete payload required for parse/hash
            val bytes = input.readBytes()
            PlatformReadHandle(
                snapshot = snapshot.copy(digest = bytes.sha256Hex(), length = bytes.size.toULong()),
                bytes = bytes,
            )
        }

    override fun <T> readStream(
        treeUri: String,
        path: String,
        documentHandle: String?,
        consume: DocumentStreamReader<T>,
    ): T {
        val root = treeUri.toProviderTreeUri()
        val target = WorkspaceTarget.Relative(path)
        val (uri, snapshot) = if (documentHandle == null) {
            val leaf = paths.resolveChain(root, treeUri, path).leaf ?: errorNotFound("Missing document: $path")
            val snapshot = queries.observe(leaf, target, SnapshotDigestMode.METADATA_ONLY)
                ?: errorNotFound("Missing document: $path")
            leaf.uri to snapshot
        } else {
            val uri = DocumentsContract.buildDocumentUriUsingTree(root, documentHandle)
            val snapshot = queries.querySnapshot(uri, target, documentHandle, SnapshotDigestMode.METADATA_ONLY)
                ?: errorNotFound("Missing document metadata for opaque handle")
            uri to snapshot
        }
        if (snapshot.kind != DocumentKind.FILE) throw documentReadRequiresFile()
        val stream = contentResolver.openInputStream(uri)
            ?: errorIo("openInputStream returned null for $path")
        return stream.use { input -> consume(snapshot, input) }
    }

    override fun write(
        treeUri: String,
        path: String,
        source: DocumentPayload,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = writer.writeToDocument(treeUri, path, source, mode, mimeType, arbitrate)

    override fun move(
        treeUri: String,
        source: String,
        target: String,
        targetTreeUri: String,
    ): PlatformDocumentSnapshot = writer.move(treeUri, source, target, targetTreeUri)

    override fun delete(treeUri: String, path: String) {
        val root = treeUri.toProviderTreeUri()
        val chain = paths.resolveChain(root, treeUri, path)
        val leaf = chain.leaf ?: return
        if (DocumentsContract.deleteDocument(contentResolver, leaf.uri)) {
            paths.listings.noteChildRemoved(treeUri, chain.parentDocId, path.substringAfterLast('/'), leaf.documentId)
        }
    }
}

/** A cached ID is usable only while both its display name and direct parent still match. */
private class DocumentPathResolver(
    contentResolver: ContentResolver,
    private val queries: DocumentSnapshotQueries,
    val listings: DocumentListingCache,
    inFlightListings: ConcurrentHashMap<Triple<String, String, String>, CompletableFuture<InFlightListingResult>>,
) {
    private val lister = ParentDirectoryLister(contentResolver, listings, inFlightListings)
    private enum class Lookup { DIRECTORY, EXISTING, CREATE }

    fun resolveVerifiedDirectory(root: Uri, treeUri: String, path: String): String? {
        var parentDocId = selectedSafDocumentId(treeUri, root)
        val segments = path.split('/').filter(String::isNotEmpty)
        if (segments.isEmpty()) return null
        for (segment in segments) {
            parentDocId = verifiedParent(root, treeUri, parentDocId, segment) ?: return null
        }
        return parentDocId
    }

    fun resolveChain(root: Uri, treeUri: String, path: String, mode: WriteMode? = null): DocumentChain {
        val segments = path.split('/').filter(String::isNotEmpty)
        require(segments.isNotEmpty()) { "document path must not be empty" }
        var parentDocId = selectedSafDocumentId(treeUri, root)
        val parents = segments.dropLast(1)
        for ((index, segment) in parents.withIndex()) {
            val childDocId = verifiedParent(root, treeUri, parentDocId, segment)
                ?: return DocumentChain(
                    leaf = null,
                    parentDocId = parentDocId,
                    missingDirs = parents.drop(index),
                )
            parentDocId = childDocId
        }
        val lookup = if (mode == WriteMode.CREATE) Lookup.CREATE else Lookup.EXISTING
        return DocumentChain(
            leaf = resolveChild(root, treeUri, parentDocId, segments.last(), lookup),
            parentDocId = parentDocId,
            missingDirs = emptyList(),
        )
    }

    fun verifiedParent(root: Uri, treeUri: String, parentDocId: String, name: String): String? =
        resolveChild(root, treeUri, parentDocId, name, Lookup.DIRECTORY)?.documentId

    fun liveChild(root: Uri, treeUri: String, parentDocId: String, name: String): String? =
        lister.liveChild(root, treeUri, parentDocId, name)

    private fun resolveChild(
        root: Uri,
        treeUri: String,
        parentDocId: String,
        name: String,
        lookup: Lookup,
    ): ResolvedDocument? {
        val cached = listings.lookupChild(treeUri, parentDocId, name)
        if (cached is ChildLookup.Found) {
            val candidate = resolvedDocument(root, cached.id)
            val observation = queries.metadata(candidate, name)
            if (observation is DocumentPresence.Present) {
                val metadata = observation.snapshot
                val correctKind = lookup != Lookup.DIRECTORY || metadata.kind == DocumentKind.DIRECTORY
                if (metadata.displayName == name && correctKind && queries.hasDirectParent(
                        candidate.uri,
                        parentDocId,
                        cached.id,
                    )
                ) {
                    return candidate.copy(metadata = metadata)
                }
            }
            listings.invalidateChild(treeUri, parentDocId, name, cached.id)
        } else if (lookup == Lookup.CREATE && cached == ChildLookup.AbsentFromListing) {
            // New files still require an exact provider receipt before the name becomes visible.
            return null
        }
        val live = liveChild(root, treeUri, parentDocId, name) ?: return null
        return resolvedDocument(root, live)
    }
}

private class ParentDirectoryLister(
    private val contentResolver: ContentResolver,
    private val listings: DocumentListingCache,
    private val inFlightListings:
    ConcurrentHashMap<Triple<String, String, String>, CompletableFuture<InFlightListingResult>>,
) {
    fun liveChild(root: Uri, treeUri: String, parentDocId: String, name: String): String? {
        val key = Triple(treeUri, parentDocId, name)
        val created = CompletableFuture<InFlightListingResult>()
        val existing = inFlightListings.putIfAbsent(key, created)
        if (existing != null) {
            return when (val result = awaitListingResult(existing)) {
                is InFlightListingResult.Ready -> result.documentId
                InFlightListingResult.Aborted -> fetchLiveChild(root, treeUri, parentDocId, name)
            }
        }
        return try {
            val documentId = fetchLiveChild(root, treeUri, parentDocId, name)
            created.complete(InFlightListingResult.Ready(documentId))
            documentId
        } finally {
            created.complete(InFlightListingResult.Aborted)
            inFlightListings.remove(key, created)
        }
    }

    private fun fetchLiveChild(root: Uri, treeUri: String, parentDocId: String, requestedName: String): String? {
        val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(root, parentDocId)
        val ingestion = listings.beginCompleteListing(treeUri, parentDocId, "parent directory")
        val documentId = contentResolver.withCompleteDirectory(
            childUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            "parent directory",
        ) { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            var found: String? = null
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIndex)
                val id = cursor.getString(idIndex)
                if (name == null || id == null) throw incompleteDirectory("parent directory")
                if (name == requestedName) {
                    if (found != null) throw conflictingDirectoryName("parent directory")
                    found = id
                }
                ingestion.record(SafCachedChild(displayName = name, documentId = id))
            }
            InFlightListingResult.Ready(found)
        }.documentId
        ingestion.finish()
        return documentId
    }

    private fun awaitListingResult(existing: CompletableFuture<InFlightListingResult>): InFlightListingResult = try {
        existing.get()
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw interrupted
    }
}

private fun resolvedDocument(root: Uri, documentId: String): ResolvedDocument = ResolvedDocument(
    documentId = documentId,
    uri = DocumentsContract.buildDocumentUriUsingTree(root, documentId),
)

private data class ResolvedDocument(
    val documentId: String,
    val uri: Uri,
    val metadata: PlatformDocumentSnapshot? = null,
)

/**
 * One live-walk observation for a write: the resolved leaf (if present), the document id the
 * create anchors to, the live listing of that parent, and the parent segments still missing.
 */
private data class DocumentChain(val leaf: ResolvedDocument?, val parentDocId: String, val missingDirs: List<String>)

private sealed interface DocumentPresence {
    data class Present(val snapshot: PlatformDocumentSnapshot) : DocumentPresence
    data object Missing : DocumentPresence
}

/** Only an empty result or an explicit provider not-found response proves absence. */
private class DocumentSnapshotQueries(private val contentResolver: ContentResolver) {
    fun metadata(document: ResolvedDocument, name: String): DocumentPresence = try {
        val snapshot = querySnapshot(
            document.uri,
            WorkspaceTarget.Relative(name),
            document.documentId,
            SnapshotDigestMode.METADATA_ONLY,
        )
        if (snapshot == null) DocumentPresence.Missing else DocumentPresence.Present(snapshot)
    } catch (_: FileNotFoundException) {
        DocumentPresence.Missing
    }

    fun observe(
        document: ResolvedDocument,
        target: WorkspaceTarget.Relative,
        digest: SnapshotDigestMode,
    ): PlatformDocumentSnapshot? {
        val name = target.path.substringAfterLast('/')
        val current = document.metadata ?: when (val observed = metadata(document, name)) {
            DocumentPresence.Missing -> return null
            is DocumentPresence.Present -> observed.snapshot
        }
        if (current.displayName != name) return null
        val hash = if (digest == SnapshotDigestMode.CONTENT && current.kind == DocumentKind.FILE) {
            digestDocument(document.uri)
        } else {
            null
        }
        return current.copy(target = target, digest = hash)
    }

    /**
     * Confirms [documentUri] is still a direct child of [expectedParentDocId]; providers
     * lacking `findDocumentPath` fail closed so moved files invalidate instead of aliasing.
     */
    fun hasDirectParent(documentUri: Uri, expectedParentDocId: String, expectedDocId: String): Boolean = try {
        val docPath = DocumentsContract.findDocumentPath(contentResolver, documentUri)?.path
        docPath != null &&
            docPath.size >= 2 &&
            docPath[docPath.size - 2] == expectedParentDocId &&
            docPath.last() == expectedDocId
    } catch (failure: UnsupportedOperationException) {
        // behavior-contract: silent-result-ok: no findDocumentPath; false fails closed to live listing
        Timber.d(failure, "findDocumentPath unsupported for %s", documentUri)
        false
    } catch (failure: SecurityException) {
        // behavior-contract: silent-result-ok: findDocumentPath denied; false fails closed to live listing
        Timber.d(failure, "findDocumentPath denied for %s", documentUri)
        false
    } catch (failure: IllegalArgumentException) {
        // behavior-contract: silent-result-ok: findDocumentPath rejected; false fails closed to live listing
        Timber.d(failure, "findDocumentPath rejected %s", documentUri)
        false
    } catch (failure: FileNotFoundException) {
        // behavior-contract: silent-result-ok: doc missing on findDocumentPath; false fails closed live
        Timber.d(failure, "findDocumentPath missing %s", documentUri)
        false
    }

    private fun query(document: Uri, columns: Array<String>): Cursor =
        contentResolver.query(document, columns, null, null, null) ?: throw PlatformActionAccessException(
            category = "storage",
            code = "metadata_enumeration_incomplete",
            diagnostic = "Provider returned no document metadata",
            retryDisposition = "transient",
        )

    fun queryDisplayName(documentUri: Uri): String? =
        query(documentUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    fun querySnapshot(
        documentUri: Uri,
        target: WorkspaceTarget,
        documentId: String,
        digestMode: SnapshotDigestMode,
    ): PlatformDocumentSnapshot? =
        query(documentUri, ContentResolverPlatformDocumentsGateway.DOCUMENT_PROJECTION).use { cursor ->
            if (!cursor.moveToFirst()) return null
            snapshotFromCursor(cursor, target, documentId, documentUri, digestMode)
        }

    private fun snapshotFromCursor(
        cursor: Cursor,
        target: WorkspaceTarget,
        documentId: String,
        documentUri: Uri,
        digestMode: SnapshotDigestMode,
    ): PlatformDocumentSnapshot {
        val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
        val sizeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
        val modifiedIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val mime = cursor.getString(mimeIndex)
        val kind =
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                DocumentKind.DIRECTORY
            } else {
                DocumentKind.FILE
            }
        val length =
            if (kind == DocumentKind.DIRECTORY) {
                0uL
            } else {
                cursor.getLong(sizeIndex).coerceAtLeast(0L).toULong()
            }
        val lastModified = cursor.getLong(modifiedIndex).coerceAtLeast(0L)
        val digest =
            if (kind == DocumentKind.FILE && digestMode == SnapshotDigestMode.CONTENT) {
                digestDocument(documentUri)
            } else {
                null
            }
        return PlatformDocumentSnapshot(
            target = target,
            kind = kind,
            mimeType = mime?.takeUnless { it == DocumentsContract.Document.MIME_TYPE_DIR },
            length = length,
            lastModifiedEpochMillis = lastModified,
            documentId = documentId,
            digest = digest,
            displayName = cursor.getString(nameIndex),
        )
    }

    private fun digestDocument(documentUri: Uri): String? =
        contentResolver.openInputStream(documentUri)?.use { input -> input.sha256Hex() }
}

/**
 * Create/write/move mechanics for SAF trees. Every mutation the gateway commits is recorded in
 * [DocumentPathResolver]'s per-parent listing memo, so later name resolutions keep answering
 * from verified live data instead of re-listing the provider.
 */
private class DocumentWriter(
    private val contentResolver: ContentResolver,
    private val paths: DocumentPathResolver,
    private val queries: DocumentSnapshotQueries,
    /** Per-tree verdict for providers without dual-mode (rwt) file descriptors. */
    private val twoPassTrees: MutableSet<String>,
    private val boundToProvider: Boolean,
) {
    private fun String.toProviderTreeUri(): Uri =
        if (boundToProvider) stripContentUriUserId(this).toAndroidUri() else toAndroidUri()

    fun ensureDirectory(treeUri: String, path: String): PlatformDocumentSnapshot {
        val root = treeUri.toProviderTreeUri()
        val segments = path.split('/').filter(String::isNotEmpty)
        require(segments.isNotEmpty()) { "directory path must not be empty" }
        var parentDocId = selectedSafDocumentId(treeUri, root)
        for (segment in segments) {
            val existingDocId = paths.verifiedParent(root, treeUri, parentDocId, segment)
            if (existingDocId != null) {
                parentDocId = existingDocId
                continue
            }
            val created =
                createChildDocument(
                    root,
                    treeUri,
                    parentDocId,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    segment,
                )
            parentDocId = DocumentsContract.getDocumentId(created)
        }
        // The created/existing leaf document id is already known: observe it directly instead of
        // re-walking every path segment a second time, and stay metadata-only — a directory never
        // carries a content digest.
        return queries.querySnapshot(
            documentUri = DocumentsContract.buildDocumentUriUsingTree(root, parentDocId),
            target = WorkspaceTarget.Relative(path),
            documentId = parentDocId,
            digestMode = SnapshotDigestMode.METADATA_ONLY,
        ) ?: errorIo("Created directory is not observable: $path")
    }

    /**
     * One write law for every source: replacement observes the existing target live, while a
     * create allocates a new document and proves its exact name. Arbitration and allocation
     * share the resolved chain; the create anchors to the resolved
     * parent, the payload streams chunk-wise while hashing, the persisted document is verified
     * by digest, and a document this write created is rolled back when any step fails. Memory
     * stays bounded by [WRITE_CHUNK_BYTES].
     */
    fun writeToDocument(
        treeUri: String,
        path: String,
        source: DocumentPayload,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome {
        val root = treeUri.toProviderTreeUri()
        val chain = paths.resolveChain(root, treeUri, path, mode)
        val existing = chain.leaf?.let { leaf ->
            queries.observe(leaf, WorkspaceTarget.Relative(path), SnapshotDigestMode.CONTENT)
                ?: errorPostcondition("Write target changed during observation: $path")
        }
        arbitrate(existing)?.let { return WriteOutcome.Satisfied(it) }
        if (chain.leaf != null && mode == WriteMode.CREATE) {
            errorPostcondition("Create refused over existing path: $path")
        }
        return source.withVerifiedInput { input ->
            val target = if (chain.leaf == null) {
                createInChain(root, treeUri, path, chain, mimeType ?: "application/octet-stream")
            } else {
                ExistingTarget(chain.leaf.uri)
            }
            var targetUri = target.uri
            val requestedName = path.substringAfterLast('/')
            try {
                val (persistedDigest, persistedLength) = writeAndVerify(treeUri, targetUri, input)
                var receipt =
                    queries.querySnapshot(
                        documentUri = targetUri,
                        target = WorkspaceTarget.Relative(path),
                        documentId = DocumentsContract.getDocumentId(targetUri),
                        digestMode = SnapshotDigestMode.METADATA_ONLY,
                    ) ?: errorIo("Written document is not observable: $path")
                // The receipt already selects the display name: a provider that sanitized the create
                // is repaired here, and only the receipt-verified name enters the listing memo.
                if (target is CreatedTarget && receipt.displayName == null) {
                    errorIo("Created document has no display name: $path")
                }
                if (target is CreatedTarget && receipt.displayName != requestedName) {
                    targetUri =
                        repairDisplayName(
                            treeUri = treeUri,
                            documentUri = targetUri,
                            parentDocId = target.parentDocId,
                            requestedName = requestedName,
                            currentName = receipt.displayName,
                            description = path,
                        )
                    receipt =
                        queries.querySnapshot(
                            documentUri = targetUri,
                            target = WorkspaceTarget.Relative(path),
                            documentId = DocumentsContract.getDocumentId(targetUri),
                            digestMode = SnapshotDigestMode.METADATA_ONLY,
                        ) ?: errorIo("Renamed document is not observable: $path")
                }
                if (target is CreatedTarget) {
                    if (receipt.displayName != requestedName) errorIo("Provider could not honor the name: $path")
                    paths.listings.noteChildAdded(
                        treeUri,
                        target.parentDocId,
                        requestedName,
                        receipt.documentId,
                        relativePath = path,
                        sizeBytes = persistedLength,
                        lastModifiedMs = receipt.lastModifiedEpochMillis,
                    )
                }
                WriteOutcome.Written(
                    receipt.copy(
                        digest = persistedDigest,
                        length = persistedLength.toULong(),
                    ),
                )
            } catch (failure: Exception) {
                if (target is CreatedTarget) {
                    rollbackCreated(treeUri, path, targetUri, target.parentDocId, requestedName, failure)
                }
                throw failure
            }
        }
    }

    /**
     * A document this write created must not survive a failed write or verification: the
     * provider delete is best-effort and a rollback failure stays attached to the failure that
     * triggered it. The parent's listing memo loses the rolled-back name in the same step.
     */
    private fun rollbackCreated(
        treeUri: String,
        path: String,
        targetUri: Uri,
        parentDocId: String,
        requestedName: String,
        failure: Exception,
    ) {
        try {
            if (!DocumentsContract.deleteDocument(contentResolver, targetUri)) {
                failure.addSuppressed(
                    IOException("Incomplete created document could not be deleted: $path"),
                )
            } else {
                paths.listings.noteChildRemoved(
                    treeUri,
                    parentDocId,
                    requestedName,
                    DocumentsContract.getDocumentId(targetUri),
                )
            }
        } catch (rollbackFailure: Exception) {
            failure.addSuppressed(rollbackFailure)
        }
    }

    fun move(treeUri: String, source: String, target: String, targetTreeUri: String): PlatformDocumentSnapshot {
        if (boundToProvider &&
            treeUri != targetTreeUri &&
            parseContentUriAuthority(treeUri) != parseContentUriAuthority(targetTreeUri)
        ) {
            errorIo("Cannot move documents across different document providers or user profiles")
        }
        val root = treeUri.toProviderTreeUri()
        val targetRoot = targetTreeUri.toProviderTreeUri()
        val sourceResolved =
            paths.resolveChain(root, treeUri, source).leaf
                ?: errorNotFound("Missing source: $source")
        val targetParentPath = target.substringBeforeLast('/', missingDelimiterValue = "")
        val targetName = target.substringAfterLast('/')
        val parentDocId =
            if (targetParentPath.isEmpty()) {
                selectedSafDocumentId(targetTreeUri, targetRoot)
            } else {
                ensureDirectory(targetTreeUri, targetParentPath).documentId
            }
        val sourceParentDocId =
            source.substringBeforeLast('/', missingDelimiterValue = "").let { parentPath ->
                if (parentPath.isEmpty()) {
                    selectedSafDocumentId(treeUri, root)
                } else {
                    paths.resolveVerifiedDirectory(root, treeUri, parentPath)
                        ?: errorNotFound("Missing source parent: $parentPath")
                }
            }
        val targetExisting = paths.resolveChain(targetRoot, targetTreeUri, target).leaf
        if (targetExisting != null && targetExisting.uri != sourceResolved.uri) {
            if (DocumentsContract.deleteDocument(contentResolver, targetExisting.uri)) {
                paths.listings.noteChildRemoved(targetTreeUri, parentDocId, targetName, targetExisting.documentId)
            }
        }
        val targetDocUri =
            if (sourceParentDocId == parentDocId) {
                sourceResolved.uri
            } else {
                DocumentsContract.moveDocument(
                    contentResolver,
                    sourceResolved.uri,
                    DocumentsContract.buildDocumentUriUsingTree(root, sourceParentDocId),
                    DocumentsContract.buildDocumentUriUsingTree(targetRoot, parentDocId),
                )?.also { movedUri ->
                    paths.listings.noteChildRemoved(
                        treeUri,
                        sourceParentDocId,
                        source.substringAfterLast('/'),
                        sourceResolved.documentId,
                    )
                    paths.listings.noteChildAdded(
                        targetTreeUri,
                        parentDocId,
                        source.substringAfterLast('/'),
                        DocumentsContract.getDocumentId(movedUri),
                    )
                } ?: errorIo("moveDocument returned null for $source -> $target")
            }
        val finalUri =
            repairDisplayName(
                treeUri = targetTreeUri,
                documentUri = targetDocUri,
                parentDocId = parentDocId,
                requestedName = targetName,
                currentName = null,
                description = target,
            )
        // The moved document's identity is the URI the provider just returned — observe it
        // directly (metadata-only) instead of re-resolving the target path through every
        // intermediate findChild query a second time.
        val receipt = queries.querySnapshot(
            documentUri = finalUri,
            target = WorkspaceTarget.Relative(target),
            documentId = DocumentsContract.getDocumentId(finalUri),
            digestMode = SnapshotDigestMode.METADATA_ONLY,
        ) ?: errorIo("Moved document is not observable: $target")
        if (receipt.displayName != targetName) errorIo("Provider could not honor the name: $target")
        paths.listings.noteChildAdded(targetTreeUri, parentDocId, targetName, receipt.documentId)
        return receipt
    }

    private fun repairDisplayName(
        treeUri: String,
        documentUri: Uri,
        parentDocId: String,
        requestedName: String,
        currentName: String?,
        description: String,
    ): Uri {
        val root = treeUri.toProviderTreeUri()
        val initialName = currentName ?: queries.queryDisplayName(documentUri)
        if (initialName == null || initialName == requestedName) return documentUri
        val existing = paths.liveChild(root, treeUri, parentDocId, requestedName)
        if (existing != null) {
            errorPostcondition("Cannot repair display name: $requestedName is occupied")
        }
        val renamed =
            DocumentsContract.renameDocument(contentResolver, documentUri, requestedName)
                ?: errorIo("rename failed for $description")
        paths.listings.noteChildRemoved(treeUri, parentDocId, initialName, DocumentsContract.getDocumentId(documentUri))
        return renamed
    }

    /**
     * Materialize the write target under the walk-resolved parent: create each missing directory
     * segment (recording each in the parent's listing memo), then the leaf file. The leaf create
     * is only memoized after the write receipt proves the provider-observed name.
     */
    private fun createInChain(
        root: Uri,
        treeUri: String,
        path: String,
        chain: DocumentChain,
        mimeType: String,
    ): CreatedTarget {
        var parentDocId = chain.parentDocId
        for (segment in chain.missingDirs) {
            parentDocId =
                DocumentsContract.getDocumentId(
                    createChildDocument(root, treeUri, parentDocId, DocumentsContract.Document.MIME_TYPE_DIR, segment),
                )
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(root, parentDocId)
        val uri =
            DocumentsContract.createDocument(
                contentResolver,
                parentUri,
                mimeType,
                path.substringAfterLast('/'),
            ) ?: errorIo("Failed to create document $path")
        return CreatedTarget(uri = uri, parentDocId = parentDocId)
    }

    private fun createChildDocument(
        root: Uri,
        treeUri: String,
        parentDocId: String,
        mimeType: String,
        name: String,
    ): Uri {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(root, parentDocId)
        return DocumentsContract.createDocument(contentResolver, parentUri, mimeType, name)
            ?.also { created ->
                paths.listings.noteChildAdded(treeUri, parentDocId, name, DocumentsContract.getDocumentId(created))
            }
            ?: errorIo("Failed to create document $name")
    }

    private sealed interface WriteTarget {
        val uri: Uri
    }

    private data class ExistingTarget(override val uri: Uri) : WriteTarget

    private data class CreatedTarget(override val uri: Uri, val parentDocId: String) : WriteTarget

    /**
     * Persist and prove the landed bytes. Providers with dual-mode descriptors take the
     * single-descriptor path: write, sync and readback verification share one open, so the
     * receipt attests durable bytes a crash cannot split from the fsync. Providers rejecting
     * `rwt` degrade per-tree to the two-pass stream pair.
     */
    private fun writeAndVerify(treeUri: String, targetUri: Uri, source: InputStream): Pair<String, Long> =
        if (treeUri in twoPassTrees) {
            writeTwoPassAndVerify(targetUri, source)
        } else {
            try {
                writeSyncAndVerify(targetUri, source)
            } catch (unsupported: java.io.FileNotFoundException) {
                // behavior-contract: silent-result-ok: a provider without dual-mode
                // descriptors answers openFileDescriptor with FileNotFoundException; the tree
                // then takes the two-pass stream pair for this and later writes.
                Timber.d(unsupported, "provider declined rwt descriptor for %s", treeUri)
                twoPassTrees += treeUri
                writeTwoPassAndVerify(targetUri, source)
            }
        }

    private fun writeSyncAndVerify(targetUri: Uri, source: InputStream): Pair<String, Long> {
        val pfd =
            contentResolver.openFileDescriptor(targetUri, "rwt")
                ?: throw java.io.FileNotFoundException("provider declined a read/write descriptor")
        try {
            val writtenDigest = MessageDigest.getInstance(DIGEST_ALGORITHM)
            var total = 0L
            val output = java.io.FileOutputStream(pfd.fileDescriptor)
            val buffer = ByteArray(WRITE_CHUNK_BYTES)
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                writtenDigest.update(buffer, 0, read)
                total += read
            }
            output.flush()
            try {
                pfd.fileDescriptor.sync()
            } catch (unsupported: java.io.SyncFailedException) {
                // behavior-contract: silent-result-ok: an unsyncable descriptor still verifies
                // by readback — durability matches the stream-close guarantee it replaces.
                Timber.d(unsupported, "provider descriptor refused sync")
            }
            val writtenDigestHex = writtenDigest.finishSha256Hex()
            val persisted =
                ParcelFileDescriptor.dup(pfd.fileDescriptor)?.let { dupFd ->
                    ParcelFileDescriptor.AutoCloseInputStream(dupFd).use { input ->
                        input.channel.position(0)
                        val readbackDigest = MessageDigest.getInstance(DIGEST_ALGORITHM)
                        val readBuffer = ByteArray(WRITE_CHUNK_BYTES)
                        var persistedTotal = 0L
                        while (true) {
                            val read = input.read(readBuffer)
                            if (read < 0) break
                            readbackDigest.update(readBuffer, 0, read)
                            persistedTotal += read
                        }
                        if (persistedTotal != total || readbackDigest.finishSha256Hex() != writtenDigestHex) {
                            errorPostcondition("Written document readback does not match requested bytes")
                        }
                        persistedTotal
                    }
                } ?: errorIo("Written document cannot be reopened for verification")
            return writtenDigestHex to persisted
        } finally {
            pfd.close()
        }
    }

    private fun writeTwoPassAndVerify(targetUri: Uri, source: InputStream): Pair<String, Long> {
        val writtenDigest = MessageDigest.getInstance(DIGEST_ALGORITHM)
        contentResolver.openOutputStream(targetUri, "wt")?.use { output ->
            val buffer = ByteArray(WRITE_CHUNK_BYTES)
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                writtenDigest.update(buffer, 0, read)
            }
        } ?: errorIo("openOutputStream returned null for $targetUri")
        val writtenDigestHex = writtenDigest.finishSha256Hex()
        val persisted =
            contentResolver.openInputStream(targetUri)?.use { input ->
                val readbackDigest = MessageDigest.getInstance(DIGEST_ALGORITHM)
                val buffer = ByteArray(WRITE_CHUNK_BYTES)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    readbackDigest.update(buffer, 0, read)
                    total += read
                }
                if (readbackDigest.finishSha256Hex() != writtenDigestHex) {
                    errorPostcondition("Written document readback does not match requested bytes")
                }
                total
            } ?: errorIo("Written document cannot be reopened for verification")
        return writtenDigestHex to persisted
    }

    private companion object {
        private const val DIGEST_ALGORITHM = "SHA-256"

        private const val WRITE_CHUNK_BYTES = 64 * 1024
    }
}

private data class DocumentColumnIndices(
    val idIndex: Int,
    val nameIndex: Int,
    val mimeIndex: Int,
    val sizeIndex: Int,
    val modifiedIndex: Int,
) {
    fun extractChildSnapshot(cursor: Cursor, target: WorkspaceTarget): PlatformDocumentSnapshot? {
        val name = cursor.getString(nameIndex) ?: return null
        val documentId = cursor.getString(idIndex) ?: return null
        val childPath =
            when (target) {
                is WorkspaceTarget.Root -> name
                is WorkspaceTarget.Relative -> "${target.path}/$name"
            }
        val mime = cursor.getString(mimeIndex)
        val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
        val kind = if (isDir) DocumentKind.DIRECTORY else DocumentKind.FILE
        val length = if (isDir) 0uL else cursor.getLong(sizeIndex).coerceAtLeast(0L).toULong()
        val lastModified = cursor.getLong(modifiedIndex).coerceAtLeast(0L)
        return PlatformDocumentSnapshot(
            target = WorkspaceTarget.Relative(childPath),
            kind = kind,
            mimeType = mime?.takeUnless { isDir },
            length = length,
            lastModifiedEpochMillis = lastModified,
            documentId = documentId,
            digest = null,
            displayName = name,
        )
    }

    companion object {
        fun from(cursor: Cursor): DocumentColumnIndices = DocumentColumnIndices(
            idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            mimeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE),
            sizeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE),
            modifiedIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
        )
    }
}

private fun errorNotFound(message: String): Nothing = throw PlatformActionAccessException(
    category = "storage",
    code = "document_not_found",
    diagnostic = message,
)

private fun incompleteDirectory(target: String) = PlatformActionAccessException(
    category = "storage",
    code = "metadata_enumeration_incomplete",
    diagnostic = "Directory could not be fully enumerated: $target",
    retryDisposition = "after_user_action",
)

private fun conflictingDirectoryName(target: String) = PlatformActionAccessException(
    category = "conflict",
    code = "metadata_directory_name_conflict",
    diagnostic = "Directory contains multiple documents with the same name: $target",
)

private inline fun <T : Any> ContentResolver.withCompleteDirectory(
    uri: Uri,
    projection: Array<String>,
    target: String,
    observe: (Cursor) -> T,
): T = query(uri, projection, null, null, null)?.use { cursor ->
    val extras = cursor.extras
    if (extras.getBoolean(DocumentsContract.EXTRA_LOADING)) {
        throw PlatformActionAccessException(
            category = "storage",
            code = "metadata_enumeration_loading",
            diagnostic = "Document provider is still listing: $target",
            retryDisposition = "transient",
        )
    }
    if (extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw incompleteDirectory(target)
    observe(cursor)
} ?: throw incompleteDirectory(target)

private fun errorIo(message: String): Nothing = throw PlatformActionAccessException(
    category = "storage",
    code = "platform_io_error",
    diagnostic = message,
)

private fun errorPostcondition(message: String): Nothing = throw PlatformActionAccessException(
    category = "conflict",
    code = "platform_postcondition_mismatch",
    diagnostic = message,
)
