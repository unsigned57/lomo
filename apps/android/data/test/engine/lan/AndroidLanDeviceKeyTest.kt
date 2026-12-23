package com.lomo.data.engine.lan

import com.lomo.data.testing.DataFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

class AndroidLanDeviceKeyTest : DataFunSpec() {
    init {
        test("given a P-256 public key when exported then Rust receives one canonical point") {
            val key = generate("secp256r1")

            val encoded = encodeUncompressedP256PublicKey(key)

            encoded.size shouldBe 65
            encoded.first() shouldBe 0x04
            encoded.copyOfRange(1, 33) shouldBe key.w.affineX.toFixedUnsigned(32)
            encoded.copyOfRange(33, 65) shouldBe key.w.affineY.toFixedUnsigned(32)
        }

        test("given a foreign curve when exported then the platform boundary rejects it") {
            val key = generate("secp384r1")

            shouldThrow<IllegalArgumentException> {
                encodeUncompressedP256PublicKey(key)
            }
        }
    }
}

private fun generate(curve: String): ECPublicKey = KeyPairGenerator
    .getInstance("EC")
    .apply { initialize(ECGenParameterSpec(curve)) }
    .generateKeyPair()
    .public as ECPublicKey
