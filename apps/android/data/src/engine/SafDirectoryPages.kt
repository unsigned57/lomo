package com.lomo.data.engine

import com.lomo.nativebridge.WorkspaceTarget
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal interface PagedSafDirectory {
    val treeUri: String
    val target: WorkspaceTarget
    val totalCount: Int

    fun readSlice(start: Int, end: Int): List<PlatformDocumentSnapshot>

    fun release()
}

/**
 * Bounded paginated snapshots of complete SAF directory enumerations.
 *
 * Each enumeration captures one snapshot from the provider cursor sequence. Up to
 * [IN_MEMORY_ROW_LIMIT] rows stay in memory; larger directories stream to
 * [SAF_SPOOL_CHUNK_ROWS]-row binary chunks inside [spoolDir] so neither JVM heap nor IPC bursts
 * hold huge directories, and temporary spool files are deterministically deleted on completion,
 * LRU eviction, failure, or [clear].
 */
internal class SafDirectoryPages(spoolDir: File? = null) {
    private val lock = Any()
    private val nextSnapshotId = AtomicLong(1L)
    private val spooler = SafDirectorySpooler(spoolDir)
    private val pending = object : LinkedHashMap<Long, PagedSafDirectory>(MAX_PENDING_SNAPSHOTS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, PagedSafDirectory>?): Boolean {
            val evict = size > MAX_PENDING_SNAPSHOTS
            if (evict) {
                eldest?.run { value.release() }
            }
            return evict
        }
    }

    /**
     * Orders one complete directory sequence and publishes a bounded cursor-addressed continuation.
     */
    fun begin(
        treeUri: String,
        target: WorkspaceTarget,
        pageSize: UInt,
        rows: Sequence<PlatformDocumentSnapshot>,
    ): PlatformMetadataPage {
        requirePageSize(pageSize)
        val snapshotId = nextSnapshotId.incrementAndGet()
        val limit = pageSize.toInt()
        val buffered = ArrayList<PlatformDocumentSnapshot>(INITIAL_LIST_CAPACITY)
        var spoolWriter: SnapshotSpoolWriter? = null
        var sorter: SnapshotRunSorter? = null
        var totalCount = 0
        var memoryBytes = 0L
        var keepSpool = false

        try {
            for (row in rows) {
                buffered.add(row)
                memoryBytes += row.sortMemoryBytes()
                totalCount = Math.incrementExact(totalCount)
                if (buffered.size > IN_MEMORY_ROW_LIMIT || memoryBytes > MAX_SORT_MEMORY_BYTES) {
                    if (sorter == null) {
                        val writer = spooler.createWriter(snapshotId)
                        spoolWriter = writer
                        sorter = SnapshotRunSorter(writer.dir)
                    }
                    sorter.writeRun(buffered)
                    memoryBytes = 0
                }
            }
            if (totalCount == 0) return PlatformMetadataPage(emptyList(), null)
            val entry = spoolWriter?.let { writer ->
                val sorted = checkNotNull(sorter)
                sorted.writeRun(buffered)
                sorted.finish(writer)
                SpooledPagedDirectory(treeUri, target, totalCount, writer.dir)
            } ?: run {
                sortDirectoryRows(buffered)
                InMemoryPagedDirectory(treeUri, target, buffered)
            }
            val firstCount = minOf(totalCount, limit)
            val firstPage = entry.readSlice(0, firstCount)
            if (firstCount == totalCount) {
                return PlatformMetadataPage(items = firstPage, nextCursor = null)
            }
            synchronized(lock) {
                pending[snapshotId] = entry
                keepSpool = true
            }
            return PlatformMetadataPage(items = firstPage, nextCursor = formatCursor(snapshotId, firstCount))
        } finally {
            if (!keepSpool) spoolWriter?.discard()
        }
    }

    fun first(
        treeUri: String,
        target: WorkspaceTarget,
        items: List<PlatformDocumentSnapshot>,
        pageSize: UInt,
    ): PlatformMetadataPage = begin(treeUri, target, pageSize, items.asSequence())

    fun resume(treeUri: String, target: WorkspaceTarget, cursor: String, pageSize: UInt): PlatformMetadataPage {
        requirePageSize(pageSize)
        val parsed = parseCursor(cursor)
        synchronized(lock) {
            val snapshot = pending[parsed.snapshotId] ?: throw staleCursor()
            val invalidScope = snapshot.treeUri != treeUri ||
                snapshot.target != target ||
                parsed.offset !in 1 until snapshot.totalCount
            if (invalidScope) throw invalidCursor()
            val end = parsed.offset + minOf(pageSize.toInt(), snapshot.totalCount - parsed.offset)
            val pageItems = snapshot.readSlice(parsed.offset, end)
            val nextCursor = if (end < snapshot.totalCount) {
                formatCursor(parsed.snapshotId, end)
            } else {
                pending.remove(parsed.snapshotId)?.release()
                null
            }
            return PlatformMetadataPage(items = pageItems, nextCursor = nextCursor)
        }
    }

    fun clear() {
        synchronized(lock) {
            for (entry in pending.values) {
                entry.release()
            }
            pending.clear()
        }
        spooler.clearFallback()
    }

    private class InMemoryPagedDirectory(
        override val treeUri: String,
        override val target: WorkspaceTarget,
        private val items: List<PlatformDocumentSnapshot>,
    ) : PagedSafDirectory {
        override val totalCount: Int get() = items.size

        override fun readSlice(start: Int, end: Int): List<PlatformDocumentSnapshot> =
            items.subList(start, end).toList()

        override fun release() = Unit
    }

    companion object {
        internal const val IN_MEMORY_ROW_LIMIT = 2_048
        internal const val SPOOL_CHUNK_ROWS = SAF_SPOOL_CHUNK_ROWS
        private const val INITIAL_LIST_CAPACITY = 64
        private const val MAX_SORT_MEMORY_BYTES = 4 * 1024 * 1024L
        private const val MAX_PAGE_SIZE = 512u
        private const val MAX_PENDING_SNAPSHOTS = 16

        fun requirePageSize(pageSize: UInt) {
            if (pageSize == 0u || pageSize > MAX_PAGE_SIZE) {
                throw PlatformActionAccessException(
                    category = "validation",
                    code = "invalid_page_size",
                    diagnostic = "List page size $pageSize must be in 1..$MAX_PAGE_SIZE",
                )
            }
        }
    }
}

private const val DIRECTORY_CURSOR_PREFIX = "s1."

private data class DirectoryCursor(val snapshotId: Long, val offset: Int)

private fun parseCursor(cursor: String): DirectoryCursor {
    val rest = cursor
        .takeIf { it.startsWith(DIRECTORY_CURSOR_PREFIX) }
        ?.removePrefix(DIRECTORY_CURSOR_PREFIX)
        ?: throw invalidCursor()
    val dot = rest.indexOf('.')
    val snapshotId = if (dot > 0) rest.substring(0, dot).toLongOrNull() else null
    val offset = if (dot > 0) rest.substring(dot + 1).toIntOrNull() else null
    if (snapshotId == null || offset == null) throw invalidCursor()
    return DirectoryCursor(snapshotId = snapshotId, offset = offset)
}

private fun formatCursor(snapshotId: Long, offset: Int): String = "$DIRECTORY_CURSOR_PREFIX$snapshotId.$offset"

private fun invalidCursor() = PlatformActionAccessException(
    category = "validation",
    code = "invalid_page_cursor",
    diagnostic = "Directory page cursor is invalid",
)

private fun staleCursor() = PlatformActionAccessException(
    category = "validation",
    code = "stale_directory_cursor",
    diagnostic = "Directory page cursor no longer matches a live listing snapshot",
)
