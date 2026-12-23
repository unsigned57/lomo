package com.lomo.data.engine.lan

import com.lomo.data.testing.DataFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream

class LanExactReadTest : DataFunSpec() {
    init {
        test("given short reads when a chunk is read then it is filled exactly and the rest remains") {
            val source = OneByteReads(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)))

            source.readExactly(3) shouldBe byteArrayOf(1, 2, 3)
            source.readExactly(2) shouldBe byteArrayOf(4, 5)
            source.read() shouldBe -1
        }

        test("given a source shorter than planned when a chunk is read then the transfer fails") {
            val failure =
                shouldThrow<IllegalStateException> {
                    ByteArrayInputStream(byteArrayOf(1, 2)).readExactly(3)
                }

            failure.message shouldBe "LAN attachment source ended before its planned size"
        }
    }
}

private class OneByteReads(source: InputStream) : FilterInputStream(source) {
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int = super.read(bytes, offset, minOf(length, 1))
}
