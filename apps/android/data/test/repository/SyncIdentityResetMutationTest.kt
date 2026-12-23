package com.lomo.data.repository

import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.SyncAccount
import com.lomo.data.testing.interruptAfterCommit
import com.lomo.data.testing.testPreferences
import com.lomo.data.testing.withSyncAccount
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.S3PathStyle
import com.lomo.domain.model.WebDavProvider
import com.lomo.domain.repository.GitSyncConfigurationMutationRepository
import com.lomo.domain.repository.S3SyncConfigurationMutationRepository
import com.lomo.domain.repository.WebDavSyncConfigurationMutationRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.InterruptedIOException

class SyncIdentityResetMutationTest : DataFunSpec() {
    init {

        test("git setRemoteUrl to a new account retires pending work") {
            runTest {
                withSyncAccount {
                    settings.updateGitRemoteUrl("https://example.com/old.git")

                    git.setRemoteUrl("https://example.com/new.git")

                    assertCleared()
                    settings.gitRemoteUrl.first() shouldBe "https://example.com/new.git"
                }
            }
        }

        test("git setRemoteUrl re-writing the same remote is a durable-state no-op") {
            runTest {
                withSyncAccount {
                    settings.updateGitRemoteUrl("https://example.com/repo.git")

                    git.setRemoteUrl("https://example.com/repo.git")

                    assertPreserved()
                }
            }
        }

        test("git setBranch disposes only when the branch actually changes") {
            runTest {
                withSyncAccount {
                    settings.updateGitBranch("main")

                    git.setBranch("main")
                    assertPreserved()

                    var branchAtReset: String? = null
                    beforeReset = { branchAtReset = settings.gitBranch.first() }
                    git.setBranch("dev")

                    assertCleared()
                    // Disposal observed the pre-write value: reset runs before the mutation lands.
                    branchAtReset shouldBe "main"
                    settings.gitBranch.first() shouldBe "dev"
                }
            }
        }

        test("an interrupted author change leaves a matching name and email when the account reopens") {
            runTest {
                val storage = testPreferences(backgroundScope)
                withSyncAccount(LomoDataStore(storage.interruptAfterCommit())) {
                    shouldThrow<InterruptedIOException> { git.setAuthorInfo("Rin", "rin@example.invalid") }
                }
                withSyncAccount(LomoDataStore(storage)) {
                    git.getAuthorName().first() shouldBe "Rin"
                    git.getAuthorEmail().first() shouldBe "rin@example.invalid"
                }
            }
        }

        test("git setAuthorInfo disposes durable state when either author field changes") {
            runTest {
                withSyncAccount {
                    settings.updateGitAuthor("Lomo", "git@lomo.local")

                    git.setAuthorInfo("Lomo", "git@lomo.local")
                    assertPreserved()

                    git.setAuthorInfo("Lomo", "sync@lomo.local")
                    assertCleared()
                    settings.gitAuthorEmail.first() shouldBe "sync@lomo.local"
                }
            }
        }

        test("git token and autosync writes never touch durable sync state") {
            runTest {
                withSyncAccount {

                    credentials.writeSecret(CredentialField.GIT_TOKEN, "ghp_secret")
                    git.setAutoSyncEnabled(true)
                    git.setAutoSyncInterval("15m")
                    git.setSyncOnRefreshEnabled(true)

                    assertPreserved()
                }
            }
        }

        test("s3 endpoint/region/bucket/prefix writes dispose only on real change") {
            runTest {
                withSyncAccount {
                    settings.updateS3EndpointUrl("https://s3.example")
                    settings.updateS3Region("us-east-1")
                    settings.updateS3Bucket("bucket-a")
                    settings.updateS3Prefix("lomo")

                    // Unchanged values: no disposal.
                    s3.setEndpointUrl("https://s3.example")
                    s3.setRegion("us-east-1")
                    s3.setBucket("bucket-a")
                    s3.setPrefix("lomo")
                    assertPreserved()

                    s3.setEndpointUrl("https://s3-b.example")
                    assertCleared()
                    seedPendingWork()
                    s3.setRegion("eu-west-1")
                    assertCleared()
                    seedPendingWork()
                    s3.setBucket("bucket-b")
                    assertCleared()
                    seedPendingWork()
                    s3.setPrefix("media")
                    assertCleared()
                    settings.s3Prefix.first() shouldBe "media"
                }
            }
        }

        test("s3 setAccessKeyId compares against the credential store and disposes on change") {
            runTest {
                withSyncAccount {
                    credentials.writeSecret(CredentialField.S3_ACCESS_KEY_ID, "AKIA_OLD")

                    s3.setAccessKeyId("AKIA_OLD")
                    assertPreserved()

                    s3.setAccessKeyId("AKIA_NEW")
                    assertCleared()
                    read(CredentialField.S3_ACCESS_KEY_ID) shouldBe CredentialSecretReadResult.Present("AKIA_NEW")
                }
            }
        }

        test("s3 secret tokens, path style, encryption and autosync writes never touch durable state") {
            runTest {
                withSyncAccount {

                    credentials.writeSecret(CredentialField.S3_SECRET_ACCESS_KEY, "secret")
                    credentials.writeSecret(CredentialField.S3_SESSION_TOKEN, "session")
                    credentials.writeSecret(CredentialField.S3_ENCRYPTION_PASSWORD, "pw")
                    credentials.writeSecret(CredentialField.S3_ENCRYPTION_PASSWORD2, "pw2")
                    s3.setLocalSyncDirectory("/vault")
                    s3.setPathStyle(S3PathStyle.VIRTUAL_HOSTED)
                    s3.setAutoSyncEnabled(true)
                    s3.setAutoSyncInterval("1h")
                    s3.setSyncOnRefreshEnabled(true)

                    assertPreserved()
                }
            }
        }

        test("webdav endpoint writes dispose on resolved-endpoint change only") {
            runTest {
                withSyncAccount {
                    settings.updateWebDavBaseUrl("https://dav.example/base")

                    // baseUrl is the resolved endpoint while no explicit endpointUrl exists.
                    webDav.setBaseUrl("https://dav.example/other")
                    assertCleared()

                    // With an explicit endpointUrl set, baseUrl is shadowed — no identity change.
                    settings.updateWebDavEndpointUrl("https://dav.example/endpoint")
                    seedPendingWork()
                    webDav.setBaseUrl("https://dav.example/shadowed")
                    assertPreserved()

                    // Clearing the endpointUrl falls back to baseUrl — resolved endpoint moved.
                    webDav.setEndpointUrl("")
                    assertCleared()
                }
            }
        }

        test("webdav username writes dispose on change; password and provider never do") {
            runTest {
                withSyncAccount {
                    credentials.writeSecret(CredentialField.WEBDAV_USERNAME, "alice")

                    webDav.setUsername("alice")
                    assertPreserved()

                    webDav.setUsername("bob")
                    assertCleared()
                    read(CredentialField.WEBDAV_USERNAME) shouldBe CredentialSecretReadResult.Present("bob")

                    seedPendingWork()
                    credentials.writeSecret(CredentialField.WEBDAV_PASSWORD, "p@ss")
                    webDav.setProvider(WebDavProvider.NEXTCLOUD)
                    webDav.setAutoSyncEnabled(true)
                    assertPreserved()
                }
            }
        }
    }
}

private val SyncAccount.git get() = services.get<GitSyncConfigurationMutationRepository>()
private val SyncAccount.s3 get() = services.get<S3SyncConfigurationMutationRepository>()
private val SyncAccount.webDav get() = services.get<WebDavSyncConfigurationMutationRepository>()
