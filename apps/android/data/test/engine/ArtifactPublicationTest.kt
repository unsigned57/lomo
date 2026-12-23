package com.lomo.data.engine

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.lomo.data.testing.documentProviderApi
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ExchangeArtifact
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class ArtifactPublicationTest : FunSpec() {
    init {
        documentProviderApi(Uri::class, DocumentsContract::class, ContentResolver::class)

        for (backend in DocumentBackend.entries) {
            test("$backend rejects a same-length substituted attachment without creating its destination") {
                withDocumentBackend(backend) {
                    val source = stage("approved")
                    staged.writeText("tampered")
                    publish(source).shouldBeInstanceOf<ActionOutcome.Failed>()
                    savedBytes() shouldBe null
                }
            }

            test("$backend preserves the previous note when a replacement has the wrong digest") {
                withDocumentBackend(backend) {
                    publish(stage("previous")).shouldBeInstanceOf<ActionOutcome.Applied>()
                    val baseline = current()
                    val source = stage("approved")
                    staged.writeText("tampered")
                    publish(source, baseline).shouldBeInstanceOf<ActionOutcome.Failed>()
                    savedBytes() shouldBe "previous".encodeToByteArray()
                    current() shouldBe baseline
                }
            }

            test("$backend can retry a completed attachment without overwriting it") {
                withDocumentBackend(backend) {
                    val source = stage("approved")
                    publish(source).shouldBeInstanceOf<ActionOutcome.Applied>()
                    val baseline = current()
                    publish(source).shouldBeInstanceOf<ActionOutcome.AlreadySatisfied>()
                    savedBytes() shouldBe "approved".encodeToByteArray()
                    current() shouldBe baseline
                }
            }

            test("$backend only accepts the declared exchange bytes and keeps arbitrary binary data intact") {
                withDocumentBackend(backend) {
                    val bytes = byteArrayOf(0, 9, -128, -1)
                    val source = ExchangeArtifact("payload", bytes.size.toULong(), publicationDigest(bytes))
                    exchange(source).shouldBeInstanceOf<ActionOutcome.Failed>().failure.code shouldBe
                        "exchange_artifact_missing"
                    payload.writeBytes(bytes.reversedArray())
                    exchange(source).shouldBeInstanceOf<ActionOutcome.Failed>().failure.code shouldBe
                        "exchange_artifact_mismatch"
                    savedBytes() shouldBe null
                    payload.writeBytes(bytes)
                    exchange(source).shouldBeInstanceOf<ActionOutcome.Applied>()
                    savedBytes() shouldBe bytes
                    exchange(source).shouldBeInstanceOf<ActionOutcome.AlreadySatisfied>()
                }
            }
        }

        test("an attachment modified while the provider allocates its name cannot publish different bytes") {
            withDocumentBackend(DocumentBackend.Documents) {
                val source = stage("approved")
                provider.create = { parent, mime, name ->
                    staged.writeText("tampered")
                    provider.add(name, mime = mime, parent = parent)
                }
                val result = publish(source)
                if (result is ActionOutcome.Applied) {
                    savedBytes() shouldBe "approved".encodeToByteArray()
                } else {
                    result.shouldBeInstanceOf<ActionOutcome.Failed>()
                    savedBytes() shouldBe null
                }
            }
        }
    }
}
