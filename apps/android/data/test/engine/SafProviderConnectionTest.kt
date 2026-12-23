package com.lomo.data.engine

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.net.Uri
import com.lomo.data.testing.documentProviderApi
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.io.IOException

class SafProviderConnectionTest : FunSpec() {
    init {
        documentProviderApi(ContentResolver::class)

        test("given a leased provider when reads complete then release follows the last read") {
            val fixture = ProviderConnectionFixture()
            val result = withDocumentProviderConnection(fixture.resolver, fixture.tree) { connected ->
                checkNotNull(connected.openInputStream(fixture.tree)).use { it.read() } +
                    checkNotNull(connected.openInputStream(fixture.tree)).use { it.read() }
            }
            result shouldBe 14
            fixture.reads shouldBe 2
            fixture.closed shouldBe true
        }

        test("given a failed operation when its lease unwinds then the provider closes and the error survives") {
            val fixture = ProviderConnectionFixture()
            val failure = IOException("provider write failed")
            shouldThrow<IOException> {
                withDocumentProviderConnection(fixture.resolver, fixture.tree) { connected ->
                    checkNotNull(connected.openInputStream(fixture.tree)).use { it.read() }
                    throw failure
                }
            } shouldBe failure
            fixture.closed shouldBe true
        }

        test("given an unavailable provider when acquisition runs then it fails explicitly") {
            val fixture = ProviderConnectionFixture()
            every { fixture.resolver.acquireContentProviderClient(fixture.tree) } returns null
            shouldThrow<IOException> {
                withDocumentProviderConnection(fixture.resolver, fixture.tree) { error("unreachable") }
            }.message shouldBe "Document provider is unavailable: documents.test"
            fixture.closed shouldBe false
        }
    }
}

private class ProviderConnectionFixture {
    val resolver = mockk<ContentResolver>()
    val tree = mockk<Uri>()
    var closed = false
    var reads = 0

    init {
        val client = mockk<ContentProviderClient>()
        val connected = mockk<ContentResolver>()
        every { tree.authority } returns "documents.test"
        every { resolver.acquireContentProviderClient(tree) } returns client
        every { ContentResolver.wrap(client) } returns connected
        every { resolver.openInputStream(tree) } answers { byteArrayOf(7).inputStream() }
        every { connected.openInputStream(tree) } answers {
            check(!closed) { "provider closed before the read" }
            reads += 1
            byteArrayOf(7).inputStream()
        }
        every { client.close() } answers { closed = true }
    }
}
