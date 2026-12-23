package com.lomo.app

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class TrustedLaunchSignaturePolicyTest : AppFunSpec() {
    init {
        test("given signed command when verifying same payload then signature is accepted") {
            val policy = policy()
            val payload = payload()

            val signature = policy.sign(payload)

            policy.verify(
                payload = payload,
                nonce = signature.nonce,
                signature = signature.value,
            ) shouldBe true
        }

        test("given signed command when trust material changes then signature is rejected") {
            val policy = policy()
            val payload = payload()
            val signature = policy.sign(payload)

            policy.verify(
                payload = payload.copy(action = ExternalAppCommandAction.StopRecording),
                nonce = signature.nonce,
                signature = signature.value,
            ) shouldBe false
            policy.verify(
                payload = payload.copy(source = ExternalAppCommandSource.Widget),
                nonce = signature.nonce,
                signature = signature.value,
            ) shouldBe false
            policy.verify(
                payload = payload.copy(commandId = "other-command"),
                nonce = signature.nonce,
                signature = signature.value,
            ) shouldBe false
            policy.verify(
                payload = payload.copy(expiresAtMillis = payload.expiresAtMillis + 1L),
                nonce = signature.nonce,
                signature = signature.value,
            ) shouldBe false
            policy.verify(
                payload = payload,
                nonce = "other-nonce",
                signature = signature.value,
            ) shouldBe false
            policy.verify(
                payload = payload,
                nonce = signature.nonce,
                signature = "bad-signature",
            ) shouldBe false
        }
    }
}

private fun policy(): TrustedLaunchSignaturePolicy = TrustedLaunchSignaturePolicy(
    hmacSha256 = { payload ->
        val mac = Mac.getInstance(HMAC_SHA_256)
        mac.init(SecretKeySpec("install-secret".encodeToByteArray(), HMAC_SHA_256))
        mac.doFinal(payload)
    },
    nonceProvider = { "nonce-1" },
)

private fun payload(): TrustedLaunchSignaturePayload = TrustedLaunchSignaturePayload(
    commandId = "command-1",
    action = ExternalAppCommandAction.StartRecording,
    source = ExternalAppCommandSource.DynamicShortcut,
    createdAtMillis = 1_000L,
    expiresAtMillis = 601_000L,
)
