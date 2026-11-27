package com.lomo.data.engine

/*
 * Behavior Contract:
 * - Unit under test: AndroidPlatformActionAccess.
 * - Owning layer: data Android capability edge.
 * - Priority tier: P0.
 * - Capability: execute one Rust-authored platform action against a capability-bound SAF tree or
 *   Direct filesystem root and application-private exchange files, returning typed outputs with
 *   independently verifiable length/digest/fingerprint evidence and AlreadySatisfied only after
 *   postcondition match.
 *
 * Scenarios:
 * - Given Inspect, metadata-only evidence has the same listing token and length without hashed bytes.
 * - Given a registered capability and present document, when Stat runs, then metadata carries
 *   target/kind/length/digest/fingerprint without content bytes.
 * - Given a registered Direct root, when Stat runs, then metadata is read from the bound directory
 *   without treating the path as a SAF tree URI.
 * - Given an unknown Direct token, when Stat runs, then permission failure is returned before IO.
 * - Given expected fingerprint Match and current evidence equals it, when Delete/Write is replayed,
 *   then AlreadySatisfied is returned without a second side effect.
 * - Given expected fingerprint Match and current evidence differs, when Write runs, then a structured
 *   conflict failure is returned and no write occurs.
 * - Given a revoked/unknown capability, when any action runs, then permission failure is returned
 *   before gateway access.
 * - Given ReadToExchange, when executed, then source streams into the exchange file and artifact
 *   digest/length match the written bytes.
 * - Given a ReadToExchange planned from listed metadata, when executed, then the provider's opaque
 *   document handle is used directly and mutable path lookup is not repeated.
 * - Given an escaped exchange token or workspace path, when executed, then validation fails closed.
 *
 * Observable outcomes:
 * - ActionOutcome variants, gateway call counts, exchange file bytes, evidence fields.
 *
 * TDD proof:
 * - RED: AndroidPlatformActionAccess does not exist.
 *
 * Excludes:
 * - Real ContentResolver/DocumentsContract (faked via PlatformDocumentsGateway).
 * - Batch orchestration (AndroidPlatformActionExecutor) and Rust job advancement.
 *
 * Test Change Justification:
 * - Reason category: explicit metadata observation capability.
 * - Old behavior/assertion being replaced: no existing assertions replaced; Stat remains a verified content observation.
 * - Why old assertion is no longer correct: Inspect adds metadata-only resource semantics alongside the existing action.
 * - Coverage preserved by: new Unknown-digest evidence assertion paired with the existing verified Stat control.
 * - Why this is not fitting the test to the implementation: the caller must receive the evidence depth it requested.
 * - Reason category: platform protocol contract change.
 * - Old behavior/assertion being replaced: listed documents were read by resolving their mutable path again.
 * - Why old assertion is no longer correct: listing now returns an opaque provider handle that must identify the later read.
 * - Coverage preserved by: all prior action outcomes remain covered, with handle reuse added as an observable boundary.
 * - Why this is not fitting the test to the implementation: the assertions constrain provider access and side effects, not helper structure.
 */

import com.lomo.data.testing.DataFunSpec
import com.lomo.nativebridge.ActionEvidence
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ContentDigest
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.ExchangeArtifact
import com.lomo.nativebridge.ExpectedFingerprint
import com.lomo.nativebridge.ListingView
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.StagedArtifactSource
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.security.MessageDigest

class AndroidPlatformActionAccessTest : DataFunSpec() {
    init {
        test("given a present file when Inspect runs then listing metadata is returned without content authority") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("memo.md", content = "hello", documentId = "doc-memo")
            val outcome = fixture.access.execute(
                PlatformAction.Inspect("action-inspect", CAPABILITY, WorkspaceTarget.Relative("memo.md")),
            )
            val output = outcome.shouldBeInstanceOf<ActionOutcome.Applied>().output
                .shouldBeInstanceOf<PlatformActionOutput.Stat>()
            output.metadata.evidence.length shouldBe 5uL
            output.metadata.evidence.digest shouldBe ContentDigest.Unknown
            output.metadata.evidence.fingerprint shouldBe PlatformActionEvidence.fingerprint(
                "doc-memo",
                fixture.gateway.lastModified("memo.md"),
                5uL,
            )
            fixture.gateway.sideEffectCount shouldBe 0
        }

        test("given present file when Stat runs then typed metadata evidence is returned") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("memo.md", content = "hello", documentId = "doc-memo")

            val outcome = fixture.access.execute(
                PlatformAction.Stat("action-stat", CAPABILITY, WorkspaceTarget.Relative("memo.md")),
            )

            val applied = outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
            val output = applied.output.shouldBeInstanceOf<PlatformActionOutput.Stat>()
            output.metadata.target shouldBe WorkspaceTarget.Relative("memo.md")
            output.metadata.kind shouldBe DocumentKind.FILE
            output.metadata.evidence.length shouldBe 5uL
            output.metadata.evidence.digest shouldBe ContentDigest.Verified(sha256Hex("hello".toByteArray()))
            output.metadata.evidence.fingerprint shouldBe
                PlatformActionEvidence.fingerprint(
                    documentId = "doc-memo",
                    lastModifiedEpochMillis = fixture.gateway.lastModified("memo.md"),
                    length = 5uL,
                )
            fixture.gateway.sideEffectCount shouldBe 0
        }

        test("given target already absent when delete is replayed then AlreadySatisfied without side effect") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            // Side effect already completed: path is gone. Replay verifies absence only.
            fixture.gateway.exists("trash/memo.md") shouldBe false

            val outcome =
                fixture.access.execute(
                    PlatformAction.Delete(
                        "action-delete",
                        CAPABILITY,
                        "trash/memo.md",
                        ExpectedFingerprint.Absent,
                    ),
                )

            outcome.shouldBeInstanceOf<ActionOutcome.AlreadySatisfied>()
            fixture.gateway.sideEffectCount shouldBe 0
            fixture.gateway.exists("trash/memo.md") shouldBe false
        }

        test("given present target with matching preimage when delete runs then Applied removes the file") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("trash/memo.md", content = "gone", documentId = "doc-trash")
            val evidence =
                fixture.currentEvidence(
                    path = "trash/memo.md",
                    content = "gone",
                    documentId = "doc-trash",
                )

            val outcome =
                fixture.access.execute(
                    PlatformAction.Delete(
                        "action-delete",
                        CAPABILITY,
                        "trash/memo.md",
                        ExpectedFingerprint.Match(evidence),
                    ),
                )

            outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
            fixture.gateway.sideEffectCount shouldBe 1
            fixture.gateway.exists("trash/memo.md") shouldBe false
        }

        test("given mismatched expected fingerprint when write runs then conflict without side effect") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("memo.md", content = "old", documentId = "doc-memo")
            val exchange = fixture.resolver.resolveFile("exchange-write")
            exchange.writeBytes("new-bytes".toByteArray())
            val mismatched =
                ActionEvidence(
                    length = 3uL,
                    digest = ContentDigest.Verified(sha256Hex("old".toByteArray())),
                    fingerprint = "not-the-real-fingerprint",
                )

            val outcome =
                fixture.access.execute(
                    PlatformAction.WriteFromExchange(
                        "action-write",
                        CAPABILITY,
                        ExchangeArtifact(
                            token = "exchange-write",
                            length = "new-bytes".length.toULong(),
                            digest = sha256Hex("new-bytes".toByteArray()),
                        ),
                        "memo.md",
                        WriteMode.REPLACE,
                        ExpectedFingerprint.Match(mismatched),
                    ),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "conflict"
            failed.failure.code shouldBe "platform_postcondition_mismatch"
            fixture.gateway.sideEffectCount shouldBe 0
            fixture.gateway.read("memo.md") shouldBe "old".toByteArray()
        }

        test("given unknown capability when action runs then permission fails before gateway access") {
            val fixture = Fixture()
            fixture.gateway.seedFile("memo.md", content = "x", documentId = "doc")

            val outcome =
                fixture.access.execute(
                    PlatformAction.Stat("action-stat", CAPABILITY, WorkspaceTarget.Relative("memo.md")),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "permission"
            failed.failure.code shouldBe "unknown_capability_token"
            fixture.gateway.statCount shouldBe 0
        }

        test("given readable source when ReadToExchange runs then exchange artifact matches stream") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("memo.md", content = "stream-me", documentId = "doc-memo")

            val outcome =
                fixture.access.execute(
                    PlatformAction.ReadToExchange(
                        "action-read",
                        CAPABILITY,
                        "memo.md",
                        null,
                        "exchange-read",
                        ExpectedFingerprint.Absent,
                    ),
                )

            val applied = outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
            val output = applied.output.shouldBeInstanceOf<PlatformActionOutput.ReadToExchange>()
            output.artifact.token shouldBe "exchange-read"
            output.artifact.length shouldBe "stream-me".length.toULong()
            output.artifact.digest shouldBe sha256Hex("stream-me".toByteArray())
            fixture.resolver.resolveFile("exchange-read").readBytes() shouldBe "stream-me".toByteArray()
        }

        test("given listed document handle when ReadToExchange runs then path lookup is bypassed") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("memo.md", content = "stream-me", documentId = "doc-memo")

            val outcome =
                fixture.access.execute(
                    PlatformAction.ReadToExchange(
                        actionId = "action-read-handle",
                        capabilityToken = CAPABILITY,
                        path = "renamed-after-list.md",
                        documentHandle = "doc-memo",
                        exchangeToken = "exchange-read-handle",
                        expectedSource = ExpectedFingerprint.Absent,
                    ),
                )

            outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
            fixture.gateway.handleReadCount shouldBe 1
            fixture.gateway.pathReadCount shouldBe 0
            fixture.resolver.resolveFile("exchange-read-handle").readBytes() shouldBe
                "stream-me".toByteArray()
        }

        test("given escaped exchange token when ReadToExchange runs then validation fails closed") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("memo.md", content = "x", documentId = "doc")

            val outcome =
                fixture.access.execute(
                    PlatformAction.ReadToExchange(
                        "action-read",
                        CAPABILITY,
                        "memo.md",
                        null,
                        "../escape",
                        ExpectedFingerprint.Absent,
                    ),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "validation"
            failed.failure.code shouldBe "invalid_exchange_token"
            fixture.gateway.readCount shouldBe 0
        }

        test("given provider reports document absent when Read runs then document_not_found is returned") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.readFailure = { throw java.io.FileNotFoundException("gone: memo.md") }

            val outcome =
                fixture.access.execute(
                    PlatformAction.Read(
                        "action-read-absent",
                        CAPABILITY,
                        "memo.md",
                        ExpectedFingerprint.Absent,
                    ),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "storage"
            failed.failure.code shouldBe "document_not_found"
        }

        test("given provider IO failure when Read runs then a typed storage failure is returned") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.readFailure = { throw java.io.IOException("provider stream failed") }

            val outcome =
                fixture.access.execute(
                    PlatformAction.Read(
                        "action-read-io",
                        CAPABILITY,
                        "memo.md",
                        ExpectedFingerprint.Absent,
                    ),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "storage"
            failed.failure.code shouldBe "platform_io_error"
        }

        test("given registered Direct root when Stat runs then file metadata is returned without SAF IO") {
            val root = kotlin.io.path.createTempDirectory("lomo-direct-access").toFile()
            try {
                File(root, "memo.md").writeText("hello")
                val fixture = Fixture()
                fixture.registry.registerDirect(rootPath = root, token = DIRECT_CAPABILITY)

                val outcome =
                    fixture.access.execute(
                        PlatformAction.Stat("action-stat", DIRECT_CAPABILITY, WorkspaceTarget.Relative("memo.md")),
                    )

                val applied = outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
                val output = applied.output.shouldBeInstanceOf<PlatformActionOutput.Stat>()
                output.metadata.target shouldBe WorkspaceTarget.Relative("memo.md")
                output.metadata.kind shouldBe DocumentKind.FILE
                output.metadata.evidence.length shouldBe 5uL
                output.metadata.evidence.digest shouldBe ContentDigest.Verified(sha256Hex("hello".toByteArray()))
                fixture.gateway.statCount shouldBe 0
            } finally {
                root.deleteRecursively()
            }
        }

        test("given unknown Direct token when Stat runs then permission fails before filesystem IO") {
            val fixture = Fixture()
            val outcome =
                fixture.access.execute(
                    PlatformAction.Stat("action-stat", DIRECT_CAPABILITY, WorkspaceTarget.Relative("memo.md")),
                )
            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "permission"
            failed.failure.code shouldBe "unknown_capability_token"
            fixture.gateway.statCount shouldBe 0
        }

        test("given registered Direct root when WriteFromExchange creates then file bytes persist without SAF IO") {
            val root = kotlin.io.path.createTempDirectory("lomo-direct-write").toFile()
            try {
                val fixture = Fixture()
                fixture.registry.registerDirect(rootPath = root, token = DIRECT_CAPABILITY)
                val bytes = "hello-direct".toByteArray()
                fixture.resolver.resolveFile("exchange-direct-write").writeBytes(bytes)

                val outcome =
                    fixture.access.execute(
                        PlatformAction.WriteFromExchange(
                            "action-write",
                            DIRECT_CAPABILITY,
                            ExchangeArtifact(
                                token = "exchange-direct-write",
                                length = bytes.size.toULong(),
                                digest = sha256Hex(bytes),
                            ),
                            "memo.md",
                            WriteMode.CREATE,
                            ExpectedFingerprint.Absent,
                        ),
                    )

                outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
                File(root, "memo.md").readBytes() shouldBe bytes
                fixture.gateway.sideEffectCount shouldBe 0
            } finally {
                root.deleteRecursively()
            }
        }

        test("given staged artifact when ArtifactWrite runs then source streams into the capability tree") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            val staged = File(fixture.exchangeRoot, "staged-photo.bin")
            val bytes = "artifact-bytes".toByteArray()
            staged.writeBytes(bytes)

            val outcome =
                fixture.access.execute(
                    PlatformAction.ArtifactWrite(
                        "action-artifact",
                        CAPABILITY,
                        StagedArtifactSource(
                            path = staged.absolutePath,
                            length = bytes.size.toULong(),
                            digest = sha256Hex(bytes),
                        ),
                        "media/photo.bin",
                        ExpectedFingerprint.Absent,
                    ),
                )

            outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
            fixture.gateway.read("media/photo.bin") shouldBe bytes
            fixture.gateway.sideEffectCount shouldBe 1
        }

        test("given target already holding declared digest when ArtifactWrite replays then AlreadySatisfied") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            val bytes = "artifact-bytes".toByteArray()
            fixture.gateway.seedFile("media/photo.bin", content = "artifact-bytes", documentId = "doc-media")
            val staged = File(fixture.exchangeRoot, "staged-photo.bin")
            staged.writeBytes(bytes)

            val outcome =
                fixture.access.execute(
                    PlatformAction.ArtifactWrite(
                        "action-artifact",
                        CAPABILITY,
                        StagedArtifactSource(
                            path = staged.absolutePath,
                            length = bytes.size.toULong(),
                            digest = sha256Hex(bytes),
                        ),
                        "media/photo.bin",
                        ExpectedFingerprint.Absent,
                    ),
                )

            outcome.shouldBeInstanceOf<ActionOutcome.AlreadySatisfied>()
            fixture.gateway.sideEffectCount shouldBe 0
        }

        test("given third-party target when ArtifactWrite runs then conflict fails closed before publish") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.seedFile("media/photo.bin", content = "other-bytes", documentId = "doc-media")
            val staged = File(fixture.exchangeRoot, "staged-photo.bin")
            val bytes = "artifact-bytes".toByteArray()
            staged.writeBytes(bytes)

            val outcome =
                fixture.access.execute(
                    PlatformAction.ArtifactWrite(
                        "action-artifact",
                        CAPABILITY,
                        StagedArtifactSource(
                            path = staged.absolutePath,
                            length = bytes.size.toULong(),
                            digest = sha256Hex(bytes),
                        ),
                        "media/photo.bin",
                        ExpectedFingerprint.Absent,
                    ),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "conflict"
            failed.failure.code shouldBe "platform_postcondition_mismatch"
            fixture.gateway.sideEffectCount shouldBe 0
            fixture.gateway.read("media/photo.bin") shouldBe "other-bytes".toByteArray()
        }

        test("given staged source disagreeing with declared digest when ArtifactWrite runs then fails closed") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            val staged = File(fixture.exchangeRoot, "staged-photo.bin")
            staged.writeBytes("real-bytes".toByteArray())

            val outcome =
                fixture.access.execute(
                    PlatformAction.ArtifactWrite(
                        "action-artifact",
                        CAPABILITY,
                        StagedArtifactSource(
                            path = staged.absolutePath,
                            length = 99uL,
                            digest = "0".repeat(64),
                        ),
                        "media/photo.bin",
                        ExpectedFingerprint.Absent,
                    ),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.code shouldBe "artifact_source_missing"
            fixture.gateway.exists("media/photo.bin") shouldBe false
            fixture.gateway.sideEffectCount shouldBe 0
        }

        test("given registered Direct root when ArtifactWrite runs then file bytes persist without SAF IO") {
            val root = kotlin.io.path.createTempDirectory("lomo-direct-artifact").toFile()
            val staged = kotlin.io.path.createTempFile("lomo-staged-artifact").toFile()
            try {
                File(root, "media").mkdirs()
                val bytes = "direct-artifact-bytes".toByteArray()
                staged.writeBytes(bytes)
                val fixture = Fixture()
                fixture.registry.registerDirect(rootPath = root, token = DIRECT_CAPABILITY)

                val outcome =
                    fixture.access.execute(
                        PlatformAction.ArtifactWrite(
                            "action-artifact",
                            DIRECT_CAPABILITY,
                            StagedArtifactSource(
                                path = staged.absolutePath,
                                length = bytes.size.toULong(),
                                digest = sha256Hex(bytes),
                            ),
                            "media/photo.bin",
                            ExpectedFingerprint.Absent,
                        ),
                    )

                outcome.shouldBeInstanceOf<ActionOutcome.Applied>()
                File(root, "media/photo.bin").readBytes() shouldBe bytes
                fixture.gateway.sideEffectCount shouldBe 0
            } finally {
                staged.delete()
                root.deleteRecursively()
            }
        }

        test("given Direct root with symlink child when ListChildren runs then enumeration is incomplete") {
            val root = kotlin.io.path.createTempDirectory("lomo-direct-list").toFile()
            val outside = kotlin.io.path.createTempFile("lomo-direct-list-outside", ".md")
            try {
                java.nio.file.Files.writeString(outside, "secret-outside")
                java.nio.file.Files.createSymbolicLink(root.toPath().resolve("escape.md"), outside)
                val fixture = Fixture()
                fixture.registry.registerDirect(rootPath = root, token = DIRECT_CAPABILITY)

                val outcome =
                    fixture.access.execute(
                        PlatformAction.ListChildren(
                            "action-list",
                            DIRECT_CAPABILITY,
                            WorkspaceTarget.Root,
                            null,
                            16u,
                            ListingView.WORKSPACE,
                        ),
                    )

                val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
                failed.failure.category shouldBe "storage"
                failed.failure.code shouldBe "metadata_enumeration_incomplete"
                fixture.gateway.statCount shouldBe 0
            } finally {
                java.nio.file.Files.deleteIfExists(outside)
                root.deleteRecursively()
            }
        }

        test("given provider raises RemoteException when Read runs then structured transient failure is returned") {
            val fixture = Fixture()
            fixture.registry.register(treeUri = TREE_URI, token = CAPABILITY)
            fixture.gateway.readFailure = { throw android.os.DeadObjectException("provider process restarted") }

            val outcome =
                fixture.access.execute(
                    PlatformAction.Read(
                        "action-read-dead",
                        CAPABILITY,
                        "memo.md",
                        ExpectedFingerprint.Absent,
                    ),
                )

            val failed = outcome.shouldBeInstanceOf<ActionOutcome.Failed>()
            failed.failure.category shouldBe "storage"
            failed.failure.code shouldBe "platform_provider_disconnected"
            failed.failure.retryDisposition shouldBe "transient"
        }
    }

    private class Fixture {
        val registry = CapabilityRegistry()
        val exchangeRoot = kotlin.io.path.createTempDirectory("lomo-exchange-access").toFile()
        val resolver = ExchangeResolver(exchangeRoot)
        val gateway = FakePlatformDocumentsGateway()
        val access =
            AndroidPlatformActionAccess(
                registry = registry,
                exchange = resolver,
                documents = gateway,
            )

        fun currentEvidence(path: String, content: String, documentId: String): ActionEvidence = ActionEvidence(
            length = content.length.toULong(),
            digest = ContentDigest.Verified(sha256Hex(content.toByteArray())),
            fingerprint =
            PlatformActionEvidence.fingerprint(
                documentId = documentId,
                lastModifiedEpochMillis = gateway.lastModified(path),
                length = content.length.toULong(),
            ),
        )
    }

    private companion object {
        const val CAPABILITY = "saf-root-1"
        const val TREE_URI = "content://com.lomo.nativesmoke.documents/tree/root"
        const val DIRECT_CAPABILITY = "cap-direct-root-1"
    }
}

private fun sha256Hex(bytes: ByteArray): String = MessageDigest
    .getInstance("SHA-256")
    .digest(bytes)
    .joinToString(separator = "") { byte -> "%02x".format(byte) }

/**
 * In-memory SAF tree collaborator. Records side-effecting mutations so replay tests can prove
 * AlreadySatisfied does not re-execute Android writes.
 */
internal class FakePlatformDocumentsGateway : PlatformDocumentsGateway {
    private data class Node(
        val documentId: String,
        val kind: DocumentKind,
        val mimeType: String?,
        val bytes: ByteArray,
        val lastModified: Long,
    )

    private val files = linkedMapOf<String, Node>()
    var sideEffectCount: Int = 0
        private set
    var statCount: Int = 0
        private set
    var readCount: Int = 0
        private set
    var pathReadCount: Int = 0
        private set
    var handleReadCount: Int = 0
        private set

    fun seedFile(path: String, content: String, documentId: String, lastModified: Long = 1_700_000_000_000L) {
        files[path] =
            Node(
                documentId = documentId,
                kind = DocumentKind.FILE,
                mimeType = "text/markdown",
                bytes = content.toByteArray(),
                lastModified = lastModified,
            )
    }

    fun exists(path: String): Boolean = files.containsKey(path)

    fun read(path: String): ByteArray? = files[path]?.bytes?.copyOf()

    fun lastModified(path: String): Long = files.getValue(path).lastModified

    override fun stat(
        treeUri: String,
        target: WorkspaceTarget,
        digest: SnapshotDigestMode,
    ): PlatformDocumentSnapshot? {
        statCount += 1
        return when (target) {
            is WorkspaceTarget.Root ->
                PlatformDocumentSnapshot(
                    target = WorkspaceTarget.Root,
                    kind = DocumentKind.DIRECTORY,
                    mimeType = null,
                    length = 0uL,
                    lastModifiedEpochMillis = 0L,
                    documentId = "root",
                    digest = null,
                )

            is WorkspaceTarget.Relative -> files[target.path]?.toSnapshot(target, digest)
        }
    }

    override fun listChildren(
        treeUri: String,
        target: WorkspaceTarget,
        cursor: String?,
        pageSize: UInt,
    ): PlatformMetadataPage {
        val prefix =
            when (target) {
                is WorkspaceTarget.Root -> ""
                is WorkspaceTarget.Relative -> target.path.trimEnd('/') + "/"
            }
        val items =
            files.entries
                .filter { (path, _) ->
                    if (prefix.isEmpty()) {
                        !path.contains('/')
                    } else {
                        path.startsWith(prefix) && !path.removePrefix(prefix).contains('/')
                    }
                }.map { (path, node) ->
                    node.toSnapshot(WorkspaceTarget.Relative(path), SnapshotDigestMode.METADATA_ONLY)
                }.take(pageSize.toInt())
        return PlatformMetadataPage(items = items, nextCursor = null)
    }

    override fun ensureDirectory(treeUri: String, path: String): PlatformDocumentSnapshot {
        sideEffectCount += 1
        val node =
            files.getOrPut(path) {
                Node(
                    documentId = "dir-$path",
                    kind = DocumentKind.DIRECTORY,
                    mimeType = null,
                    bytes = ByteArray(0),
                    lastModified = 1L,
                )
            }
        return node.toSnapshot(WorkspaceTarget.Relative(path))
    }

    var readFailure: (() -> Nothing)? = null

    override fun openRead(treeUri: String, path: String): PlatformReadHandle {
        readCount += 1
        pathReadCount += 1
        readFailure?.invoke()
        val node =
            files[path]
                ?: throw PlatformActionAccessException(
                    category = "storage",
                    code = "document_not_found",
                    diagnostic = "missing $path",
                )
        return PlatformReadHandle(
            snapshot = node.toSnapshot(WorkspaceTarget.Relative(path)),
            bytes = node.bytes.copyOf(),
        )
    }

    override fun <T> readStream(
        treeUri: String,
        path: String,
        documentHandle: String?,
        consume: DocumentStreamReader<T>,
    ): T {
        readCount += 1
        readFailure?.invoke()
        val node = if (documentHandle == null) {
            pathReadCount += 1
            files[path]
        } else {
            handleReadCount += 1
            files.values.singleOrNull { it.documentId == documentHandle }
        } ?: throw PlatformActionAccessException(
            category = "storage",
            code = "document_not_found",
            diagnostic = "missing source: ${documentHandle ?: path}",
        )
        return node.bytes.inputStream().use { input -> consume(node.toSnapshot(WorkspaceTarget.Relative(path)), input) }
    }

    override fun writeFromExchange(
        treeUri: String,
        path: String,
        bytes: ByteArray,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome {
        val existing = files[path]
        arbitrate(existing?.toSnapshot(WorkspaceTarget.Relative(path), SnapshotDigestMode.CONTENT))
            ?.let { return WriteOutcome.Satisfied(it) }
        if (mode == WriteMode.CREATE && existing != null) {
            error("create refused over existing path")
        }
        sideEffectCount += 1
        val node =
            Node(
                documentId = existing?.documentId ?: "doc-$path",
                kind = DocumentKind.FILE,
                mimeType = mimeType ?: "application/octet-stream",
                bytes = bytes.copyOf(),
                lastModified = (existing?.lastModified ?: 0L) + 1L,
            )
        files[path] = node
        return WriteOutcome.Written(node.toSnapshot(WorkspaceTarget.Relative(path)))
    }

    override fun writeFromFile(
        treeUri: String,
        path: String,
        source: java.io.File,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = writeFromExchange(
        treeUri,
        path,
        source.readBytes(),
        if (files.containsKey(path)) WriteMode.REPLACE else WriteMode.CREATE,
        mimeType,
        arbitrate,
    )

    override fun move(
        treeUri: String,
        source: String,
        target: String,
        targetTreeUri: String,
    ): PlatformDocumentSnapshot {
        sideEffectCount += 1
        val node =
            files.remove(source)
                ?: throw PlatformActionAccessException(
                    category = "storage",
                    code = "document_not_found",
                    diagnostic = "missing source",
                )
        files[target] = node.copy(documentId = "doc-$target", lastModified = node.lastModified + 1)
        return files.getValue(target).toSnapshot(
            WorkspaceTarget.Relative(target),
            SnapshotDigestMode.METADATA_ONLY,
        )
    }

    override fun delete(treeUri: String, path: String) {
        sideEffectCount += 1
        files.remove(path)
    }

    private fun Node.toSnapshot(
        target: WorkspaceTarget,
        digest: SnapshotDigestMode = SnapshotDigestMode.CONTENT,
    ): PlatformDocumentSnapshot = PlatformDocumentSnapshot(
        target = target,
        kind = kind,
        mimeType = mimeType,
        length = bytes.size.toULong(),
        lastModifiedEpochMillis = lastModified,
        documentId = documentId,
        digest =
        if (digest == SnapshotDigestMode.CONTENT && kind == DocumentKind.FILE) {
            sha256Hex(bytes)
        } else {
            null
        },
    )
}
