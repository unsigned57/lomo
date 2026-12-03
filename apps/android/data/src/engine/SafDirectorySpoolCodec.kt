package com.lomo.data.engine

import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.WorkspaceTarget
import java.io.DataInputStream
import java.io.DataOutputStream

internal fun writeSnapshot(out: DataOutputStream, row: PlatformDocumentSnapshot) {
    writeLengthString(out, row.listingPath())
    out.writeByte(if (row.kind == DocumentKind.DIRECTORY) 1 else 0)
    writeOptionalLengthString(out, row.mimeType)
    out.writeLong(row.length.toLong())
    out.writeLong(row.lastModifiedEpochMillis)
    writeLengthString(out, row.documentId)
    writeOptionalLengthString(out, row.digest)
    writeOptionalLengthString(out, row.displayName)
}

internal fun readSnapshot(input: DataInputStream): PlatformDocumentSnapshot = PlatformDocumentSnapshot(
    target = WorkspaceTarget.Relative(readLengthString(input)),
    kind = if (input.readByte().toInt() == 1) DocumentKind.DIRECTORY else DocumentKind.FILE,
    mimeType = readOptionalLengthString(input),
    length = input.readLong().toULong(),
    lastModifiedEpochMillis = input.readLong(),
    documentId = readLengthString(input),
    digest = readOptionalLengthString(input),
    displayName = readOptionalLengthString(input),
)

private fun writeLengthString(out: DataOutputStream, value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    out.writeInt(bytes.size)
    out.write(bytes)
}

private fun readLengthString(input: DataInputStream): String {
    val length = input.readInt()
    val bytes = ByteArray(length)
    input.readFully(bytes)
    return String(bytes, Charsets.UTF_8)
}

private fun writeOptionalLengthString(out: DataOutputStream, value: String?) {
    out.writeBoolean(value != null)
    if (value != null) writeLengthString(out, value)
}

private fun readOptionalLengthString(input: DataInputStream): String? =
    if (input.readBoolean()) readLengthString(input) else null
