package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe

class SyncBackendTypeTest : DomainFunSpec() {
    init {
        test("given defined backend strings when parsed then exact enum is returned") {
            mapOf(
                "none" to SyncBackendType.NONE,
                "git" to SyncBackendType.GIT,
                "webdav" to SyncBackendType.WEBDAV,
                "s3" to SyncBackendType.S3,
                "inbox" to SyncBackendType.INBOX,
            ).forEach { (raw, expected) ->
                SyncBackendType.fromStorageValue(raw) shouldBe expected
            }
        }

        test("given an unrecognized backend string when parsed then unknown is returned") {
            SyncBackendType.fromStorageValue("bogus-backend") shouldBe SyncBackendType.UNKNOWN
            SyncBackendType.fromStorageValue("GIT2") shouldBe SyncBackendType.UNKNOWN
        }

        test("given absent or blank storage value when parsed then none is returned") {
            SyncBackendType.fromStorageValue(null) shouldBe SyncBackendType.NONE
            SyncBackendType.fromStorageValue("") shouldBe SyncBackendType.NONE
            SyncBackendType.fromStorageValue("   ") shouldBe SyncBackendType.NONE
        }

        test("given a backend enum when stored then the storage value round-trips") {
            SyncBackendType.entries
                .filter { it != SyncBackendType.UNKNOWN }
                .forEach { backend ->
                    SyncBackendType.fromStorageValue(backend.storageValue()) shouldBe backend
                }
        }
    }
}
