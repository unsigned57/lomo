package com.lomo.data.engine

import com.lomo.data.testing.fakes.MemoryDocumentProvider
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ExchangeArtifact
import com.lomo.nativebridge.ExpectedFingerprint
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.StagedArtifactSource
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory

internal enum class DocumentBackend { Direct, Documents }

internal class DocumentPublication(private val backend: DocumentBackend, root: File) {
    val provider = MemoryDocumentProvider()
    val staged = File(root, "staged")
    val notes = File(root, "library").apply { check(mkdir()) }
    private val scratch = File(root, "exchange")
    private val resolver = ExchangeResolver(scratch)
    val payload = resolver.resolveFile("payload")
    val access = AndroidPlatformActionAccess(
        CapabilityRegistry().apply {
            when (backend) {
                DocumentBackend.Direct -> registerDirect(rootPath = notes, token = LIBRARY_GRANT)
                DocumentBackend.Documents -> register(treeUri = provider.grant, token = LIBRARY_GRANT)
            }
        },
        resolver,
        ContentResolverPlatformDocumentsGateway(provider.resolver, transientRetryDelaysMillis = longArrayOf(0, 0)),
    )

    fun stage(text: String): StagedArtifactSource {
        val bytes = text.encodeToByteArray()
        staged.writeBytes(bytes)
        return StagedArtifactSource(staged.absolutePath, bytes.size.toULong(), publicationDigest(bytes))
    }

    fun current(): ExpectedFingerprint.Match {
        val result = access.execute(
            PlatformAction.Stat("stat", LIBRARY_GRANT, WorkspaceTarget.Relative(ATTACHMENT_FILE)),
        )
        val metadata = result.shouldBeInstanceOf<ActionOutcome.Applied>().output
            .shouldBeInstanceOf<PlatformActionOutput.Stat>().metadata
        return ExpectedFingerprint.Match(metadata.evidence)
    }

    fun publish(source: StagedArtifactSource, expected: ExpectedFingerprint = ExpectedFingerprint.Absent) =
        access.execute(PlatformAction.ArtifactWrite("publish", LIBRARY_GRANT, source, ATTACHMENT_FILE, expected))

    fun exchange(source: ExchangeArtifact) = access.execute(
        PlatformAction.WriteFromExchange(
            "import",
            LIBRARY_GRANT,
            source,
            ATTACHMENT_FILE,
            WriteMode.CREATE,
            ExpectedFingerprint.Absent,
        ),
    )

    fun savedBytes(): ByteArray? = when (backend) {
        DocumentBackend.Direct -> File(notes, ATTACHMENT_FILE).takeIf(File::exists)?.readBytes()

        DocumentBackend.Documents -> provider.entries.values.filter { it.name == ATTACHMENT_FILE }.let { files ->
            if (files.isEmpty()) null else files.single().bytes
        }
    }

    fun pendingFiles(): List<String> = checkNotNull(scratch.list()).filterNot { it == "payload" }
}

internal fun withDocumentBackend(backend: DocumentBackend, check: DocumentPublication.() -> Unit) {
    val folder = createTempDirectory("lomo publication").toFile()
    try {
        DocumentPublication(backend, folder).apply {
            check()
            pendingFiles() shouldBe emptyList()
        }
    } finally {
        folder.deleteRecursively()
    }
}

internal fun publicationDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal const val ATTACHMENT_FILE = "attachment.bin"
internal const val LIBRARY_GRANT = "granted-library"
