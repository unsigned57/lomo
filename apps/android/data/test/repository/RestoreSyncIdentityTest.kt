package com.lomo.data.repository

import com.lomo.data.security.SecureStringReadResult
import com.lomo.data.security.SecureStringStore
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.MemorySecureStringStore
import com.lomo.data.testing.fakes.memoryCredentials
import com.lomo.data.testing.withSyncAccount
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialSecretReadResult
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class RestoreSyncIdentityTest : DataFunSpec() {
    init {
        test("restoring an equivalent S3 prefix keeps pending work and a different prefix invalidates it") {
            runTest {
                withSyncAccount {
                    settings.setRemoteSyncBackendType("s3")
                    settings.updateS3EndpointUrl("https://s3.example")
                    settings.updateS3Region("us-east-1")
                    settings.updateS3Bucket("bucket")
                    settings.updateS3Prefix("media")
                    credentials.writeSecret(CredentialField.S3_ACCESS_KEY_ID, "access")
                    credentials.writeSecret(CredentialField.S3_SECRET_ACCESS_KEY, "secret")
                    val store = services.get<MigrationSettingsStore>()
                    val backup = store.snapshot()
                    store.restore(backup.copy(preferences = backup.preferences + ("s3Prefix" to "media/")))
                    assertPreserved()
                    store.restore(backup.copy(preferences = backup.preferences + ("s3Prefix" to "other")))
                    assertCleared()
                    settings.s3Prefix.first() shouldBe "other"
                }
            }
        }

        test("restoring a different WebDAV base matters only if it becomes the effective endpoint") {
            runTest {
                withSyncAccount {
                    settings.setRemoteSyncBackendType("webdav")
                    settings.updateWebDavBaseUrl("https://dav.example/base")
                    settings.updateWebDavEndpointUrl("https://dav.example/endpoint")
                    credentials.writeSecret(CredentialField.WEBDAV_USERNAME, "alice")
                    credentials.writeSecret(CredentialField.WEBDAV_PASSWORD, "secret")
                    val store = services.get<MigrationSettingsStore>()
                    val backup = store.snapshot()
                    val updated = backup.preferences + ("webDavBaseUrl" to "https://dav.example/other")
                    store.restore(backup.copy(preferences = updated))
                    assertPreserved()
                    store.restore(backup.copy(preferences = updated - "webDavEndpointUrl"))
                    assertCleared()
                    settings.webDavEndpointUrl.first() shouldBe null
                    settings.webDavBaseUrl.first() shouldBe "https://dav.example/other"
                }
            }
        }

        test("a credentials-only restore can switch accounts without changing the remote") {
            runTest {
                withSyncAccount {
                    settings.setRemoteSyncBackendType("git")
                    settings.updateGitRemoteUrl("https://example.com/repo.git")
                    credentials.writeSecret(CredentialField.GIT_USERNAME, "alice")
                    services.get<MigrationSettingsStore>().restore(
                        MigrationSettingsSnapshot(sensitive = mapOf("gitUsername" to "bob")),
                    )
                    assertCleared()
                    read(CredentialField.GIT_USERNAME) shouldBe CredentialSecretReadResult.Present("bob")
                    settings.gitRemoteUrl.first() shouldBe "https://example.com/repo.git"
                }
            }
        }

        test("an omitted account clears pending sync once, repeating the restore preserves new work") {
            runTest {
                withSyncAccount {
                    settings.setRemoteSyncBackendType("webdav")
                    settings.updateWebDavEndpointUrl("https://dav.example/endpoint")
                    credentials.writeSecret(CredentialField.WEBDAV_USERNAME, "alice")
                    val store = services.get<MigrationSettingsStore>()
                    store.restore(MigrationSettingsSnapshot())
                    assertCleared()
                    read(CredentialField.WEBDAV_USERNAME) shouldBe CredentialSecretReadResult.Missing
                    seedPendingWork()
                    store.restore(MigrationSettingsSnapshot())
                    assertPreserved()
                }
            }
        }

        test("an unreadable account blocks both replacing and clearing credentials") {
            runTest {
                val unreadable = object : SecureStringStore by MemorySecureStringStore() {
                    override fun readString(key: String): SecureStringReadResult =
                        SecureStringReadResult.Unreadable(IllegalStateException("unavailable"))
                }
                val fixture = migrationStore(
                    credentials = RestoreCredentials(memoryCredentials(webDavStore = unreadable)),
                )
                fixture.dataStore.setRemoteSyncBackendType("webdav")
                fixture.credentials.writeSecret(CredentialField.GIT_TOKEN, "original")
                for (sensitive in listOf(emptyMap(), mapOf("webDavStoredUsername" to "alice"))) {
                    shouldThrow<IllegalStateException> {
                        fixture.store.restore(MigrationSettingsSnapshot(sensitive = sensitive))
                    }
                    fixture.credentials.value(CredentialField.GIT_TOKEN) shouldBe "original"
                    fixture.dataStore.syncBackendType.first() shouldBe "webdav"
                }
            }
        }

        test("changing the selected Git remote retires queued work before exposing the new address") {
            runTest {
                withSyncAccount {
                    settings.setRemoteSyncBackendType("git")
                    settings.updateGitRemoteUrl("https://old.example/repo.git")
                    credentials.writeSecret(CredentialField.GIT_TOKEN, "token")
                    val store = services.get<MigrationSettingsStore>()
                    val backup = store.snapshot()
                    val updated = backup.preferences + ("gitRemoteUrl" to "https://new.example/repo.git")
                    beforeReset = { settings.gitRemoteUrl.first() shouldBe "https://old.example/repo.git" }
                    store.restore(backup.copy(preferences = updated))
                    assertCleared()
                    settings.gitRemoteUrl.first() shouldBe "https://new.example/repo.git"
                }
            }
        }

        test("restoring the same Git identity or a change to an inactive S3 bucket keeps pending work") {
            runTest {
                withSyncAccount {
                    settings.setRemoteSyncBackendType("git")
                    settings.updateGitRemoteUrl("https://same.example/repo.git")
                    settings.updateGitAuthor("Alice", "alice@example.invalid")
                    credentials.writeSecret(CredentialField.GIT_TOKEN, "token")
                    credentials.writeSecret(CredentialField.GIT_USERNAME, "gituser")
                    val store = services.get<MigrationSettingsStore>()
                    val backup = store.snapshot()
                    store.restore(backup)
                    assertPreserved()
                    store.restore(backup.copy(preferences = backup.preferences + ("s3Bucket" to "moved-bucket")))
                    settings.s3Bucket.first() shouldBe "moved-bucket"
                    assertPreserved()
                }
            }
        }

        test("switching providers through a restore discards pending work for the old account") {
            runTest {
                withSyncAccount {
                    val store = services.get<MigrationSettingsStore>()
                    store.restore(
                        MigrationSettingsSnapshot(
                            preferences = fullValidPreferencePayload(mapOf("syncBackendType" to "s3")),
                            sensitive = mapOf("s3AccessKeyId" to "access", "s3SecretAccessKey" to "secret"),
                        ),
                    )
                    assertCleared()
                    settings.syncBackendType.first() shouldBe "s3"
                }
            }
        }
    }
}
