package com.lomo.domain.usecase

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class PersistShareImageUseCaseTest : DomainFunSpec() {
    private val image = object : SharePngSource {
        var closed = 0

        override suspend fun writeTo(output: OutputStream) {
            check(closed == 0)
            output.write(byteArrayOf(7, 9))
        }

        override fun close() {
            closed++
        }
    }

    init {
        test("a memo share streams the complete card before releasing the image") {
            val bytes = ByteArrayOutputStream()
            val save = PersistShareImageUseCase { prefix, write ->
                write(bytes)
                "$prefix.png"
            }

            save.memo(image) shouldBe "memo_share.png"
            bytes.toByteArray().toList() shouldBe listOf<Byte>(7, 9)
            image.closed shouldBe 1
        }

        test("an unavailable cache still releases the screenshot") {
            val save = PersistShareImageUseCase { _, _ -> throw IOException("disk full") }

            shouldThrow<IOException> { save.statistics(image) }
            image.closed shouldBe 1
        }

        test("a cancelled share propagates cancellation and releases the image") {
            val save = PersistShareImageUseCase { _, write ->
                write(ByteArrayOutputStream())
                throw CancellationException("cancelled before publish")
            }

            shouldThrow<CancellationException> { save.memo(image) }
            image.closed shouldBe 1
        }
    }
}
