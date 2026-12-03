package com.lomo.data.engine

import com.lomo.nativebridge.WorkspaceTarget
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.PriorityQueue

internal const val SAF_SPOOL_CHUNK_ROWS = 512

/** Owns chunked binary spool storage for large SAF directory snapshots that exceed L1 memory limits. */
internal class SafDirectorySpooler(private val configuredSpoolDir: File? = null) {
    private val lock = Any()
    private var ownedFallbackDir: File? = null

    fun createWriter(snapshotId: Long): SnapshotSpoolWriter {
        val dir = allocateSnapshotDir(snapshotId)
        return SnapshotSpoolWriter(dir)
    }

    fun clearFallback() {
        val dir = synchronized(lock) {
            val previous = ownedFallbackDir
            ownedFallbackDir = null
            previous
        }
        dir?.let(::deleteSpoolTree)
    }

    private fun allocateSnapshotDir(snapshotId: Long): File {
        val base = configuredSpoolDir?.also { it.mkdirs() } ?: synchronized(lock) {
            ownedFallbackDir ?: Files.createTempDirectory("lomo-saf-spool-").toFile().also {
                ownedFallbackDir = it
            }
        }
        return File(base, "snap-$snapshotId").also { dir ->
            deleteSpoolTree(dir)
            dir.mkdirs()
        }
    }
}

internal class SnapshotSpoolWriter(val dir: File) {
    private val chunkBuffer = ArrayList<PlatformDocumentSnapshot>(SAF_SPOOL_CHUNK_ROWS)
    private var nextChunkIndex = 0

    fun append(row: PlatformDocumentSnapshot) {
        chunkBuffer.add(row)
        if (chunkBuffer.size == SAF_SPOOL_CHUNK_ROWS) {
            writeChunkFile(chunkFile(dir, nextChunkIndex), chunkBuffer)
            nextChunkIndex += 1
            chunkBuffer.clear()
        }
    }

    fun finish() {
        if (chunkBuffer.isNotEmpty()) {
            writeChunkFile(chunkFile(dir, nextChunkIndex), chunkBuffer)
            chunkBuffer.clear()
        }
    }

    fun discard() {
        deleteSpoolTree(dir)
    }
}

/** Orders arbitrary provider cursor rows using at most one bounded run buffer and 16 readers. */
internal class SnapshotRunSorter(private val dir: File) {
    private data class Run(val file: File, val size: Int)
    private class Head(val reader: DataInputStream, var remaining: Int, var row: PlatformDocumentSnapshot)

    private var serial = 0
    private val runs = ArrayList<Run>()

    fun writeRun(rows: MutableList<PlatformDocumentSnapshot>) {
        if (rows.isEmpty()) return
        sortDirectoryRows(rows)
        val file = nextRunFile()
        writeChunkFile(file, rows)
        runs.add(Run(file, rows.size))
        rows.clear()
    }

    fun finish(writer: SnapshotSpoolWriter) {
        var level: List<Run> = runs
        while (level.size > MAX_MERGE_INPUTS) {
            level = level.chunked(MAX_MERGE_INPUTS).map(::mergeToRun)
        }
        merge(level, writer::append)
        level.forEach(::removeRun)
        writer.finish()
    }

    private fun mergeToRun(inputs: List<Run>): Run {
        val output = nextRunFile()
        val size = inputs.fold(0) { total, run -> Math.addExact(total, run.size) }
        DataOutputStream(BufferedOutputStream(output.outputStream())).use { writer ->
            writer.writeInt(size)
            merge(inputs) { row -> writeSnapshot(writer, row) }
        }
        inputs.forEach(::removeRun)
        return Run(output, size)
    }

    private fun merge(inputs: List<Run>, emit: (PlatformDocumentSnapshot) -> Unit) {
        val heap = PriorityQueue<Head>(compareBy(DIRECTORY_PATH_ORDER) { head -> head.row })
        withInputRuns(inputs, 0, heap) {
            var previous: PlatformDocumentSnapshot? = null
            while (heap.isNotEmpty()) {
                val head = heap.remove()
                previous?.let { checkDistinct(it, head.row) }
                emit(head.row)
                previous = head.row
                if (head.remaining > 0) {
                    head.row = readSnapshot(head.reader)
                    head.remaining -= 1
                    heap.add(head)
                }
            }
        }
    }

    private fun withInputRuns(inputs: List<Run>, index: Int, heap: PriorityQueue<Head>, merge: () -> Unit) {
        val run = inputs.getOrNull(index)
        if (run == null) {
            merge()
            return
        }
        DataInputStream(BufferedInputStream(run.file.inputStream())).use { input ->
            val count = input.readInt()
            if (count != run.size || count <= 0) throw IOException("Invalid SAF directory sort run")
            heap.add(Head(input, count - 1, readSnapshot(input)))
            withInputRuns(inputs, index + 1, heap, merge)
        }
    }

    private fun nextRunFile(): File = File(dir, "sort-${serial++}.bin")

    private fun removeRun(run: Run) {
        if (!run.file.delete()) throw IOException("Unable to remove completed SAF directory sort run")
    }

    private companion object {
        const val MAX_MERGE_INPUTS = 16
    }
}

internal fun sortDirectoryRows(rows: MutableList<PlatformDocumentSnapshot>) {
    rows.sortWith(DIRECTORY_PATH_ORDER)
    var previous: PlatformDocumentSnapshot? = null
    for (row in rows) {
        previous?.let { checkDistinct(it, row) }
        previous = row
    }
}

internal fun PlatformDocumentSnapshot.sortMemoryBytes(): Long {
    val path = listingPath()
    return SNAPSHOT_FIXED_BYTES + UTF16_BYTES_PER_CHAR * (
        path.length.toLong() + documentId.length +
            (displayName?.length ?: 0) + (digest?.length ?: 0) + (mimeType?.length ?: 0)
        )
}

private val DIRECTORY_PATH_ORDER = Comparator<PlatformDocumentSnapshot> { left, right ->
    compareCodePoints(left.listingPath(), right.listingPath())
}

internal fun PlatformDocumentSnapshot.listingPath(): String = (target as? WorkspaceTarget.Relative)?.path
    ?: throw IOException("A SAF directory entry must have a relative path")

private fun compareCodePoints(left: String, right: String): Int {
    var offset = 0
    while (offset < left.length && offset < right.length) {
        val a = left.codePointAt(offset)
        val b = right.codePointAt(offset)
        if (a != b) return a.compareTo(b)
        offset += Character.charCount(a)
    }
    return left.length.compareTo(right.length)
}

private fun checkDistinct(previous: PlatformDocumentSnapshot, current: PlatformDocumentSnapshot) {
    if (previous.target == current.target) {
        throw PlatformActionAccessException(
            category = "conflict",
            code = "metadata_directory_name_conflict",
            diagnostic = "Directory contains duplicate entries for ${current.listingPath()}",
        )
    }
}

internal class SpooledPagedDirectory(
    override val treeUri: String,
    override val target: WorkspaceTarget,
    override val totalCount: Int,
    private val dir: File,
) : PagedSafDirectory {
    override fun readSlice(start: Int, end: Int): List<PlatformDocumentSnapshot> {
        val out = ArrayList<PlatformDocumentSnapshot>(end - start)
        val firstChunk = start / SAF_SPOOL_CHUNK_ROWS
        val lastChunk = (end - 1) / SAF_SPOOL_CHUNK_ROWS
        for (chunkIdx in firstChunk..lastChunk) {
            val chunkRows = readChunkFile(chunkFile(dir, chunkIdx))
            val chunkBase = chunkIdx * SAF_SPOOL_CHUNK_ROWS
            val localStart = maxOf(0, start - chunkBase)
            val localEnd = minOf(chunkRows.size, end - chunkBase)
            for (idx in localStart until localEnd) {
                out.add(chunkRows[idx])
            }
        }
        return out
    }

    override fun release() {
        deleteSpoolTree(dir)
    }
}

private fun deleteSpoolTree(dir: File) {
    // behavior-contract: blocking-io-ok: SAF spool cleanup runs synchronously on platform executor/close
    dir.deleteRecursively()
}

private fun chunkFile(dir: File, chunkIndex: Int): File = File(dir, "chunk-$chunkIndex.bin")

private fun writeChunkFile(file: File, rows: List<PlatformDocumentSnapshot>) {
    DataOutputStream(BufferedOutputStream(file.outputStream())).use { out ->
        out.writeInt(rows.size)
        for (row in rows) {
            writeSnapshot(out, row)
        }
    }
}

private fun readChunkFile(file: File): List<PlatformDocumentSnapshot> =
    DataInputStream(BufferedInputStream(file.inputStream())).use { input ->
        val count = input.readInt()
        if (count !in 1..SAF_SPOOL_CHUNK_ROWS) throw IOException("Invalid SAF directory spool chunk")
        List(count) { readSnapshot(input) }
    }

private const val SNAPSHOT_FIXED_BYTES = 96L
private const val UTF16_BYTES_PER_CHAR = 2L
