package com.lomo.data.engine

import android.content.ContentResolver
import android.net.Uri
import android.os.DeadObjectException
import android.provider.DocumentsContract
import com.lomo.data.testing.documentProviderApi
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ContentDigest
import com.lomo.nativebridge.ExchangeArtifact
import com.lomo.nativebridge.ExpectedFingerprint
import com.lomo.nativebridge.ListingView
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionBatch
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AndroidPlatformActionAccessTest : FunSpec() {
    init {
        documentProviderApi(Uri::class, DocumentsContract::class, ContentResolver::class)

        for (backend in DocumentBackend.entries) {
            test("$backend metadata inspection does not read the document and stat proves its actual bytes") {
                withDocumentBackend(backend) {
                    publish(stage("hello")).shouldBeInstanceOf<ActionOutcome.Applied>()
                    provider.readBudget = 0
                    val target = WorkspaceTarget.Relative(ATTACHMENT_FILE)
                    val result = access.execute(PlatformAction.Inspect("inspect", LIBRARY_GRANT, target))
                    val listing = result.shouldBeInstanceOf<ActionOutcome.Applied>().output
                        .shouldBeInstanceOf<PlatformActionOutput.Stat>().metadata.evidence
                    listing.length shouldBe 5uL
                    listing.digest shouldBe ContentDigest.Unknown
                    provider.readBudget = 1
                    val complete = current().evidence
                    complete.digest shouldBe ContentDigest.Verified(publicationDigest("hello".encodeToByteArray()))
                    complete.fingerprint shouldBe listing.fingerprint
                }
            }

            test("$backend writes and deletes refuse stale targets and replaying a completed delete is safe") {
                withDocumentBackend(backend) {
                    publish(stage("first")).shouldBeInstanceOf<ActionOutcome.Applied>()
                    val stale = current()
                    publish(stage("later"), stale).shouldBeInstanceOf<ActionOutcome.Applied>()
                    val replacement = "mine".encodeToByteArray()
                    payload.writeBytes(replacement)
                    val edit = PlatformAction.WriteFromExchange(
                        "edit",
                        LIBRARY_GRANT,
                        ExchangeArtifact("payload", replacement.size.toULong(), publicationDigest(replacement)),
                        ATTACHMENT_FILE,
                        WriteMode.REPLACE,
                        stale,
                    )
                    val rejected = access.execute(edit).shouldBeInstanceOf<ActionOutcome.Failed>()
                    rejected.failure.category shouldBe "conflict"
                    rejected.failure.code shouldBe "platform_postcondition_mismatch"
                    val delete = PlatformAction.Delete("delete", LIBRARY_GRANT, ATTACHMENT_FILE, stale)
                    access.execute(
                        delete,
                    ).shouldBeInstanceOf<ActionOutcome.Failed>().failure.category shouldBe "conflict"
                    savedBytes() shouldBe "later".encodeToByteArray()
                    val confirmed = delete.copy(expectedTarget = current())
                    access.execute(confirmed).shouldBeInstanceOf<ActionOutcome.Applied>()
                    savedBytes() shouldBe null
                    access.execute(confirmed).shouldBeInstanceOf<ActionOutcome.AlreadySatisfied>()
                    savedBytes() shouldBe null
                }
            }

            test("$backend aborts a stale read without replacing an earlier exchange publication") {
                withDocumentBackend(backend) {
                    val bytes = "first".encodeToByteArray()
                    publish(stage("first")).shouldBeInstanceOf<ActionOutcome.Applied>()
                    val expected = current()
                    val action = PlatformAction.ReadToExchange(
                        "read",
                        LIBRARY_GRANT,
                        ATTACHMENT_FILE,
                        null,
                        "payload",
                        expected,
                    )
                    val result = access.execute(action).shouldBeInstanceOf<ActionOutcome.Applied>()
                    val output = result.output.shouldBeInstanceOf<PlatformActionOutput.ReadToExchange>()
                    output.artifact shouldBe ExchangeArtifact("payload", bytes.size.toULong(), publicationDigest(bytes))
                    payload.readBytes() shouldBe bytes
                    publish(stage("later"), expected).shouldBeInstanceOf<ActionOutcome.Applied>()
                    access.execute(
                        action,
                    ).shouldBeInstanceOf<ActionOutcome.Failed>().failure.category shouldBe "conflict"
                    payload.readBytes() shouldBe bytes
                }
            }

            test("$backend rejects a missing grant and escaped exchange token before reading content") {
                withDocumentBackend(backend) {
                    provider.readBudget = 0
                    val stat = PlatformAction.Stat("stat", "unknown", WorkspaceTarget.Relative(ATTACHMENT_FILE))
                    val missing = access.execute(stat).shouldBeInstanceOf<ActionOutcome.Failed>().failure
                    missing.category shouldBe "permission"
                    missing.code shouldBe "unknown_capability_token"
                    val escaped = PlatformAction.ReadToExchange(
                        "read",
                        LIBRARY_GRANT,
                        ATTACHMENT_FILE,
                        null,
                        "../outside",
                        ExpectedFingerprint.Absent,
                    )
                    access.execute(escaped).shouldBeInstanceOf<ActionOutcome.Failed>().failure.code shouldBe
                        "invalid_exchange_token"
                    payload.exists() shouldBe false
                }
            }

            test("$backend refuses to overwrite another file or publish a missing portion of an attachment") {
                withDocumentBackend(backend) {
                    publish(stage("keep")).shouldBeInstanceOf<ActionOutcome.Applied>()
                    val replacement = stage("different")
                    publish(replacement).shouldBeInstanceOf<ActionOutcome.Failed>().failure.category shouldBe "conflict"
                    staged.writeText("part")
                    publish(replacement, current()).shouldBeInstanceOf<ActionOutcome.Failed>().failure.code shouldBe
                        "artifact_source_missing"
                    savedBytes() shouldBe "keep".encodeToByteArray()
                }
            }
        }

        test("the document ID still selects the correct bytes after a rename without listing its parent again") {
            withDocumentBackend(DocumentBackend.Documents) {
                val bytes = "source".encodeToByteArray()
                val file = provider.add("new-name", bytes)
                provider.listingBudget = 0
                val read = PlatformAction.ReadToExchange(
                    "read",
                    LIBRARY_GRANT,
                    "old-name",
                    file.id,
                    "payload",
                    ExpectedFingerprint.Absent,
                )
                access.execute(read).shouldBeInstanceOf<ActionOutcome.Applied>()
                payload.readBytes() shouldBe bytes
            }
        }

        test("a missing note, an I/O error and a disconnected document provider give distinct recovery information") {
            withDocumentBackend(DocumentBackend.Documents) {
                val action = PlatformAction.Read("read", LIBRARY_GRANT, ATTACHMENT_FILE, ExpectedFingerprint.Absent)
                fun failure() = access.execute(action).shouldBeInstanceOf<ActionOutcome.Failed>().failure
                failure().code shouldBe "document_not_found"
                provider.add(ATTACHMENT_FILE)
                provider.input = { throw IOException("provider stream failed") }
                failure().code shouldBe "platform_io_error"
                provider.input = { throw DeadObjectException("provider restarted") }
                val disconnected = failure()
                disconnected.category shouldBe "storage"
                disconnected.code shouldBe "platform_provider_disconnected"
                disconnected.retryDisposition shouldBe "transient"
            }
        }

        test("a symbolic link out of a direct library cannot be mistaken for a complete directory listing") {
            withDocumentBackend(DocumentBackend.Direct) {
                stage("outside")
                Files.createSymbolicLink(notes.toPath().resolve("escape.md"), staged.toPath())
                val list = PlatformAction.ListChildren(
                    "list",
                    LIBRARY_GRANT,
                    WorkspaceTarget.Root,
                    null,
                    16u,
                    ListingView.WORKSPACE,
                )
                val error = access.execute(list).shouldBeInstanceOf<ActionOutcome.Failed>().failure
                error.category shouldBe "storage"
                error.code shouldBe "metadata_enumeration_incomplete"
            }
        }

        test("the provider can service overlapping journal reads while the caller receives answers in source order") {
            withDocumentBackend(DocumentBackend.Documents) {
                val bothReading = CyclicBarrier(2)
                val names = listOf("first", "second")
                val requests = names.map { name ->
                    val entry = provider.add("$name.md", name.encodeToByteArray())
                    provider.document(entry.id)
                    PlatformAction.Read(name, LIBRARY_GRANT, requireNotNull(entry.name), ExpectedFingerprint.Absent)
                }
                provider.input = {
                    bothReading.await(5, TimeUnit.SECONDS)
                    it.bytes.inputStream()
                }
                Executors.newFixedThreadPool(2).use { pool ->
                    val executor = AndroidPlatformActionExecutor(access, { 0L }, pool)
                    val result = executor.execute(PlatformActionBatch(1u, "job", "batch", 1u, 100uL, requests))
                    result.actionResults.map { it.actionId } shouldBe names
                    result.actionResults.map { action ->
                        action.outcome.shouldBeInstanceOf<ActionOutcome.Applied>().output
                            .shouldBeInstanceOf<PlatformActionOutput.Read>().bytes.decodeToString()
                    } shouldBe names
                }
            }
        }

        test("a 24 MiB exchange streams into the library without allocating a copy the size of the attachment") {
            withDocumentBackend(DocumentBackend.Direct) {
                val part = ByteArray(64 * 1024) { it.toByte() }
                val digest = MessageDigest.getInstance("SHA-256")
                payload.outputStream().use { output ->
                    repeat(384) {
                        output.write(part)
                        digest.update(part)
                    }
                }
                val source = ExchangeArtifact(
                    "payload",
                    payload.length().toULong(),
                    digest.digest().joinToString("") { "%02x".format(it) },
                )
                val runtime = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                val before = runtime.currentThreadAllocatedBytes
                val result = exchange(source)
                val allocated = runtime.currentThreadAllocatedBytes - before
                result.shouldBeInstanceOf<ActionOutcome.Applied>()
                allocated shouldBeLessThan payload.length() / 2
                current().evidence.digest shouldBe ContentDigest.Verified(source.digest)
            }
        }
    }
}
