package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class SettingsSyncMessagesTest : AppFunSpec() {
    init {
        test("the first actionable sync detail survives exception wrappers and following retry noise") {
            for (provider in listOf("Git", "S3", "WebDAV")) {
                val message = "IllegalStateException: $provider sync failed\n TLS handshake timed out \nretrying"
                actionableSyncDetail(message) shouldBe "TLS handshake timed out"
            }
            actionableSyncDetail("Inbox needs attention") shouldBe "Inbox needs attention"
        }

        test("bare exceptions and generic wrappers leave the localized recovery instruction visible") {
            for (detail in listOf(
                null,
                " ",
                "java.net.SocketTimeoutException",
                "S3 connection failed",
                "Git sync failed",
            )) {
                actionableSyncDetail(detail) shouldBe null
            }
        }
    }
}
