package com.lomo.data.testing.fakes

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.IdentityHashMap

/** A document provider with opaque IDs. External edits change the same files the app sees. */
internal class MemoryDocumentProvider(val grant: String = "content://com.lomo.documents/tree/root") {
    class Entry(val id: String, var name: String?, var parent: String, val mime: String, var bytes: ByteArray) {
        fun column(key: String): Any? = when (key) {
            Document.COLUMN_DOCUMENT_ID -> id
            Document.COLUMN_DISPLAY_NAME -> name
            Document.COLUMN_MIME_TYPE -> mime
            Document.COLUMN_SIZE -> bytes.size.toLong()
            Document.COLUMN_LAST_MODIFIED -> 1_754_300_000_000L
            else -> error("unsupported column $key")
        }
    }

    val resolver = mockk<ContentResolver>()
    val tree = mockk<Uri>()
    val root = "root"
    val entries = mutableMapOf<String, Entry>()
    private val documentIds = IdentityHashMap<Uri, String>()
    private val parents = IdentityHashMap<Uri, String>()
    private val handles = mutableMapOf<String, Uri>()
    private val childHandles = mutableMapOf<String, Uri>()
    private var nextId = 0

    var listingBudget = Int.MAX_VALUE
    var readBudget = Int.MAX_VALUE
    var listingExtras: () -> Bundle? = { completeDirectoryExtras }
    var supportsPaths = true
    var metadataAvailable: (String) -> Boolean = { true }
    var create: (String, String, String) -> Entry? = { parent, mime, name -> add(name, parent = parent, mime = mime) }
    var rename: (Entry, String) -> Entry? = { file, name -> file.apply { this.name = name } }
    var input: (Entry) -> InputStream = { it.bytes.inputStream() }
    var output: (Entry) -> OutputStream? = { file ->
        object : ByteArrayOutputStream() {
            override fun close() {
                file.bytes = toByteArray()
            }
        }
    }

    fun add(
        name: String?,
        bytes: ByteArray = ByteArray(0),
        parent: String = root,
        mime: String = "text/markdown",
    ): Entry {
        val entry = Entry("id-" + nextId++, name, parent, mime, bytes)
        entries[entry.id] = entry
        return entry
    }

    fun directory(name: String, parent: String = root) = add(name, parent = parent, mime = Document.MIME_TYPE_DIR)

    fun document(id: String): Uri = handles.getOrPut(id) {
        mockk<Uri>().also {
            documentIds[it] = id
            every { it.toString() } returns "$grant/document/$id"
        }
    }

    private fun children(id: String) = childHandles.getOrPut(id) {
        mockk<Uri>().also { parents[it] = id }
    }

    private fun entry(uri: Uri) = entries.getValue(documentIds.getValue(uri))

    private fun query(uri: Uri, columns: Array<String>): Cursor? {
        val parent = parents[uri]
        val rows: Collection<Entry>
        val extras: Bundle
        if (parent == null) {
            val id = documentIds.getValue(uri)
            if (!metadataAvailable(id)) return null
            rows = listOfNotNull(entries[id])
            extras = completeDirectoryExtras
        } else {
            check(listingBudget-- > 0) { "provider listing budget exhausted" }
            extras = listingExtras() ?: return null
            rows = entries.values.filter { it.parent == parent }
        }
        return FakeCursor(columns, rows.map { columns.map(it::column) }, extras)
    }

    init {
        every { Uri.parse(grant) } returns tree
        every { tree.toString() } returns grant
        every { DocumentsContract.getTreeDocumentId(tree) } returns root
        every { DocumentsContract.buildDocumentUriUsingTree(tree, any()) } answers { document(secondArg()) }
        every { DocumentsContract.buildChildDocumentsUriUsingTree(tree, any()) } answers { children(secondArg()) }
        every { DocumentsContract.getDocumentId(any()) } answers { documentIds.getValue(firstArg()) }
        every { DocumentsContract.findDocumentPath(resolver, any()) } answers {
            if (!supportsPaths) throw UnsupportedOperationException("no document paths")
            val id = documentIds.getValue(secondArg())
            val entry = entries[id] ?: throw FileNotFoundException(id)
            mockk<DocumentsContract.Path> { every { path } returns listOf(entry.parent, entry.id) }
        }
        every { resolver.query(any(), any<Array<String>>(), null, null, null) } answers {
            query(firstArg(), secondArg())
        }
        every { resolver.openInputStream(any()) } answers {
            check(readBudget-- > 0) { "provider content read budget exhausted" }
            input(entry(firstArg()))
        }
        // This provider only supports stream access. Device flows exercise real file descriptors.
        every { resolver.openFileDescriptor(any(), any()) } returns null
        every { resolver.openOutputStream(any(), any()) } answers { output(entry(firstArg())) }
        every { DocumentsContract.createDocument(resolver, any(), any(), any()) } answers {
            create(documentIds.getValue(secondArg()), thirdArg(), arg(3))?.let { document(it.id) }
        }
        every { DocumentsContract.renameDocument(resolver, any(), any()) } answers {
            rename(entry(secondArg()), thirdArg())?.let { document(it.id) }
        }
        every { DocumentsContract.moveDocument(resolver, any(), any(), any()) } answers {
            val file = entry(secondArg())
            check(file.parent == documentIds.getValue(thirdArg()))
            file.parent = documentIds.getValue(arg(3))
            document(file.id)
        }
        every { DocumentsContract.deleteDocument(resolver, any()) } answers {
            entries.remove(documentIds.getValue(secondArg())) != null
        }
    }
}
