package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

class ExchangeResolverTest : DataFunSpec() {
    init {
        test("given valid token when resolved then file stays under exchange root") {
            val root = kotlin.io.path.createTempDirectory("lomo-exchange").toFile()
            try {
                val resolver = ExchangeResolver(root)
                val file = resolver.resolveFile("exchange-read-1")

                file.canonicalPath shouldStartWith root.canonicalPath
                file.name shouldBe "exchange-read-1"
            } finally {
                root.deleteRecursively()
            }
        }

        test("given escaping token when resolved then validation fails closed") {
            val root = kotlin.io.path.createTempDirectory("lomo-exchange").toFile()
            try {
                val resolver = ExchangeResolver(root)
                shouldThrow<ExchangeResolverException> { resolver.resolveFile("../escape") }
                shouldThrow<ExchangeResolverException> { resolver.resolveFile("/abs") }
                shouldThrow<ExchangeResolverException> { resolver.resolveFile("a\\b") }
                shouldThrow<ExchangeResolverException> { resolver.resolveFile("") }
            } finally {
                root.deleteRecursively()
            }
        }

        test("a streamed exchange keeps the complete byte length and digest of non-ASCII text") {
            val root = kotlin.io.path.createTempDirectory("lomo-exchange").toFile()
            try {
                val resolver = ExchangeResolver(root)
                val bytes = "界🙂".repeat(3000).encodeToByteArray()
                val artifact = resolver.writeStreaming("payload", bytes.inputStream()) {}
                artifact.token shouldBe "payload"
                artifact.length shouldBe bytes.size.toULong()
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                artifact.digest shouldBe digest.joinToString("") { "%02x".format(it) }
                resolver.resolveFile("payload").readBytes() shouldBe bytes
            } finally {
                root.deleteRecursively()
            }
        }

        test("given a stream that fails after one chunk then its existing exchange token remains usable") {
            val root = kotlin.io.path.createTempDirectory("lomo-exchange").toFile()
            try {
                val resolver = ExchangeResolver(root)
                val original = "original artifact".encodeToByteArray()
                resolver.resolveFile("payload").writeBytes(original)
                val firstChunk = ByteArrayInputStream(ByteArray(16 * 1024))
                val source = object : InputStream() {
                    override fun read(): Int = error("exchange should read in chunks")

                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        val read = firstChunk.read(bytes, offset, length)
                        if (read < 0) throw IOException("provider disconnected")
                        return read
                    }
                }

                shouldThrow<IOException> { resolver.writeStreaming("payload", source) {} }

                resolver.resolveFile("payload").readBytes() shouldBe original
                checkNotNull(root.list()).toList() shouldBe listOf("payload")
            } finally {
                root.deleteRecursively()
            }
        }
    }
}
