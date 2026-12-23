package com.lomo.data.local.datastore

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.testLomoDataStore
import com.lomo.data.testing.withDataModules
import com.lomo.domain.model.StorageTimestampFormats
import com.lomo.domain.repository.StoragePreferencesRepository
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class LomoDataStoreDelegatesTest : DataFunSpec() {
    init {
        test("a foreign date token is left to the engine while an invalid timestamp uses the standard format") {
            runTest {
                withDataModules {
                    val settings = get<StoragePreferencesRepository>()
                    settings.setStorageFilenameFormat("unsupported")
                    settings.setStorageTimestampFormat("bad")
                    settings.getStorageFilenameFormat().first() shouldBe "unsupported"
                    settings.getStorageTimestampFormat().first() shouldBe StorageTimestampFormats.DEFAULT_PATTERN
                }
            }
        }

        test("git webdav and create draft stores persist configuration and clear empty draft") {
            runTest {
                val store = testLomoDataStore(backgroundScope)

                store.setRemoteSyncBackendType("git")
                store.updateGitAutoSyncEnabled(true)
                store.updateGitAutoSyncInterval("30m")
                store.updateGitSyncOnRefresh(true)
                store.updateGitRemoteUrl("https://example.com/repo.git")
                store.updateGitAuthor("Lomo", "lomo@example.com")
                store.updateWebDavProvider("custom")
                store.updateWebDavBaseUrl("https://dav.example.com")
                store.updateWebDavEndpointUrl("https://dav.example.com/notes")
                store.updateWebDavUsername("alice")
                store.updateWebDavAutoSyncEnabled(true)
                store.updateWebDavAutoSyncInterval("2h")
                store.updateWebDavSyncOnRefresh(true)
                store.updateS3EndpointUrl("https://s3.example.com")
                store.updateS3Bucket("vault")
                store.updateS3LocalSyncDirectory("content://tree/primary%3AObsidian")
                store.updateS3AutoSyncEnabled(true)
                store.updateS3AutoSyncInterval("6h")
                store.updateS3SyncOnRefresh(true)
                store.updateMemoCreateDraft("draft body")

                (store.gitSyncEnabled.first()).shouldBeTrue()
                (store.gitAutoSyncEnabled.first()).shouldBeTrue()
                store.gitAutoSyncInterval.first() shouldBe "30m"
                (store.gitSyncOnRefresh.first()).shouldBeTrue()
                store.syncBackendType.first() shouldBe "git"
                store.gitRemoteUrl.first() shouldBe "https://example.com/repo.git"
                store.gitAuthorName.first() shouldBe "Lomo"
                store.gitAuthorEmail.first() shouldBe "lomo@example.com"
                (store.webDavSyncEnabled.first()).shouldBeFalse()
                store.webDavProvider.first() shouldBe "custom"
                store.webDavBaseUrl.first() shouldBe "https://dav.example.com"
                store.webDavEndpointUrl.first() shouldBe "https://dav.example.com/notes"
                store.webDavUsername.first() shouldBe "alice"
                (store.webDavAutoSyncEnabled.first()).shouldBeTrue()
                store.webDavAutoSyncInterval.first() shouldBe "2h"
                (store.webDavSyncOnRefresh.first()).shouldBeTrue()
                (store.s3SyncEnabled.first()).shouldBeFalse()
                store.s3EndpointUrl.first() shouldBe "https://s3.example.com"
                store.s3Bucket.first() shouldBe "vault"
                store.s3LocalSyncDirectory.first() shouldBe "content://tree/primary%3AObsidian"
                (store.s3AutoSyncEnabled.first()).shouldBeTrue()
                store.s3AutoSyncInterval.first() shouldBe "6h"
                (store.s3SyncOnRefresh.first()).shouldBeTrue()
                store.memoCreateDraft.first() shouldBe "draft body"

                store.updateGitRemoteUrl(" ")
                store.updateWebDavBaseUrl(" ")
                store.updateWebDavEndpointUrl(null)
                store.updateWebDavUsername("")
                store.updateS3LocalSyncDirectory(" ")
                store.updateMemoCreateDraft(null)

                store.gitRemoteUrl.first().shouldBeNull()
                store.webDavBaseUrl.first().shouldBeNull()
                store.webDavEndpointUrl.first().shouldBeNull()
                store.webDavUsername.first().shouldBeNull()
                store.s3LocalSyncDirectory.first().shouldBeNull()
                store.memoCreateDraft.first().shouldBeNull()
            }
        }
    }
}
