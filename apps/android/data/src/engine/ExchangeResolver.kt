package com.lomo.data.engine

import com.lomo.nativebridge.ExchangeArtifact
import com.lomo.nativebridge.StagedArtifactSource
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Resolves opaque exchange tokens onto application-private files under [exchangeRoot].
 *
 * Tokens are not workspace paths. Absolute segments, parent traversal, blanks, and backslashes are
 * rejected before any I/O so SAF content can stream into a bounded private file only.
 */
internal class ExchangeResolver(exchangeRoot: File) {
    private val root: File = exchangeRoot.canonicalFile

    init {
        root.mkdirs()
        require(root.isDirectory) { "exchange root is not a directory: $root" }
    }

    fun resolveFile(token: String): File {
        validateToken(token)
        val candidate = File(root, token).canonicalFile
        if (!candidate.path.startsWith(root.path + File.separator) && candidate != root) {
            throw ExchangeResolverException(
                category = "validation",
                code = "invalid_exchange_token",
                diagnostic = "Exchange token escaped the exchange root",
            )
        }
        return candidate
    }

    fun exchangeSource(artifact: ExchangeArtifact): DocumentPayload {
        val file = resolveFile(artifact.token)
        if (!file.isFile) {
            throw PlatformActionAccessException("storage", "exchange_artifact_missing", "Exchange artifact is missing")
        }
        return DocumentPayload(root, file, StreamDigest(artifact.length, artifact.digest)) {
            PlatformActionAccessException(
                "validation",
                "exchange_artifact_mismatch",
                "Exchange artifact length/digest does not match the action",
            )
        }
    }

    fun stagedSource(source: StagedArtifactSource): DocumentPayload {
        val file = File(source.path)
        if (!file.isFile || file.length().toULong() != source.length) {
            throw PlatformActionAccessException(
                "storage",
                "artifact_source_missing",
                "Staged artifact source is missing or disagrees with the frozen length",
            )
        }
        return DocumentPayload(root, file, StreamDigest(source.length, source.digest)) {
            PlatformActionAccessException(
                "conflict",
                "artifact_source_mismatch",
                "Attachment bytes differ from the approved source",
            )
        }
    }

    fun writeStreaming(token: String, source: InputStream, verify: (ExchangeArtifact) -> Unit): ExchangeArtifact {
        val file = resolveFile(token)
        // behavior-contract: blocking-io-ok: runs on the platform action executor for ReadToExchange
        val pending = Files.createTempFile(root.toPath(), ".exchange-write-", ".tmp")
        try {
            val measured = Files.newOutputStream(pending).use { output -> source.measureSha256(output) }
            val artifact = ExchangeArtifact(token = token, length = measured.length, digest = measured.digest)
            verify(artifact)
            Files.move(pending, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return artifact
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    private fun validateToken(token: String) {
        if (!isValidExchangeToken(token)) {
            throw ExchangeResolverException(
                category = "validation",
                code = "invalid_exchange_token",
                diagnostic = "Exchange token must be a bounded opaque identifier without path segments",
            )
        }
    }

    private fun isValidExchangeToken(token: String): Boolean {
        if (token.isEmpty() || token.length > MAX_TOKEN_BYTES) return false
        if (token.startsWith('/') || token.contains('\\') || token.contains("..")) return false
        if (token.any { it.isISOControl() }) return false
        return token.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' || it == ':' }
    }

    private companion object {
        const val MAX_TOKEN_BYTES = 128
    }
}

internal class ExchangeResolverException(val category: String, val code: String, val diagnostic: String) :
    RuntimeException("$code: $diagnostic")

/**
 * Copy a single source under its declared byte ceiling. A direct write can validate
 * into its own atomic temporary file. A provider may truncate on open, so it must
 * receive an independent, verified stream before it can touch the destination.
 */
internal class DocumentPayload(
    private val scratch: File,
    private val file: File,
    val expected: StreamDigest,
    private val mismatch: () -> PlatformActionAccessException,
) {
    fun copyVerifiedTo(output: OutputStream) {
        val actual = file.inputStream().use { input ->
            input.measureSha256(output) { size -> if (size > expected.length) throw mismatch() }
        }
        if (actual != expected) throw mismatch()
    }

    fun <T> withVerifiedInput(consume: (InputStream) -> T): T {
        // behavior-contract: io-context-ok: SAF publication runs on the platform action executor.
        val snapshot = Files.createTempFile(scratch.toPath(), ".publish-", ".tmp")
        try {
            Files.newOutputStream(snapshot).use(::copyVerifiedTo)
            return Files.newInputStream(snapshot).use(consume)
        } finally {
            Files.deleteIfExists(snapshot)
        }
    }
}

internal data class StreamDigest(val length: ULong, val digest: String)

internal fun InputStream.measureSha256(
    copyTo: OutputStream? = null,
    checkLength: ((ULong) -> Unit)? = null,
): StreamDigest {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(16 * 1024)
    var length = 0uL
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        if (read == 0) throw IOException("Source returned no bytes before EOF")
        length += read.toULong()
        checkLength?.invoke(length)
        digest.update(buffer, 0, read)
        copyTo?.write(buffer, 0, read)
    }
    return StreamDigest(length, digest.finishSha256Hex())
}

internal fun InputStream.sha256Hex(): String = measureSha256().digest

internal fun String.sha256Hex(): String = toByteArray(Charsets.UTF_8).sha256Hex()

internal fun ByteArray.sha256Hex(): String = MessageDigest.getInstance("SHA-256").digest(this).toHexLower()

/**
 * Finishes a streaming hash and encodes it.
 *
 * [sha256Hex] *computes* a hash over content, so at a call site already holding a [MessageDigest]
 * the reading of `digest().sha256Hex()` is plausible and wrong: it hashes the digest a second time.
 * `ByteArray` cannot distinguish content from a digest of content, so the confusion is removed by
 * never handing the raw digest bytes to a call site.
 */
internal fun MessageDigest.finishSha256Hex(): String = digest().toHexLower()

private val HEX_CHARS = "0123456789abcdef".toCharArray()
private const val BYTE_MASK = 0xFF
private const val NIBBLE_SHIFT = 4
private const val NIBBLE_MASK = 0x0F

internal fun ByteArray.toHexLower(): String {
    val result = CharArray(size * 2)
    for (i in indices) {
        val byte = this[i].toInt() and BYTE_MASK
        result[i * 2] = HEX_CHARS[byte ushr NIBBLE_SHIFT]
        result[i * 2 + 1] = HEX_CHARS[byte and NIBBLE_MASK]
    }
    return String(result)
}
