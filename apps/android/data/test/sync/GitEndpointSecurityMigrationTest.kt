package com.lomo.data.sync

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.withSyncAccount
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.repository.SyncPolicyRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.IOException

class GitEndpointSecurityMigrationTest : DataFunSpec() {
    init {
        test("policy startup removes embedded account details and preserves the decoded credentials across retries") {
            runTest {
                withSyncAccount {
                    settings.updateGitRemoteUrl("https://user%40corp.com:p%3Ass%E4%B8%AD@example.com/repo.git")
                    val policy = services.get<SyncPolicyRepository>()
                    policy.applyRemoteSyncPolicy()
                    settings.gitRemoteUrl.first() shouldBe "https://example.com/repo.git"
                    read(CredentialField.GIT_TOKEN) shouldBe CredentialSecretReadResult.Present("p:ss中")
                    read(CredentialField.GIT_USERNAME) shouldBe CredentialSecretReadResult.Present("user@corp.com")
                    assertCleared()

                    seedPendingWork()
                    credentials.writeSecret(CredentialField.GIT_TOKEN, "replacement")
                    policy.applyRemoteSyncPolicy()
                    hasSyncState shouldBe true
                    read(CredentialField.GIT_TOKEN) shouldBe CredentialSecretReadResult.Present("replacement")
                }
            }
        }

        test("a legacy username does not erase a separately configured token") {
            runTest {
                withSyncAccount {
                    credentials.writeSecret(CredentialField.GIT_TOKEN, "kept")
                    settings.updateGitRemoteUrl("https://alice@example.com/repo.git")
                    services.get<SyncPolicyRepository>().applyRemoteSyncPolicy()
                    settings.gitRemoteUrl.first() shouldBe "https://example.com/repo.git"
                    read(CredentialField.GIT_USERNAME) shouldBe CredentialSecretReadResult.Present("alice")
                    read(CredentialField.GIT_TOKEN) shouldBe CredentialSecretReadResult.Present("kept")
                }
            }
        }

        test("failed cleanup cannot strand old sync state when the policy runs again") {
            runTest {
                withSyncAccount {
                    val policy = services.get<SyncPolicyRepository>()
                    settings.updateGitRemoteUrl("https://alice:password@example.com/repo.git")
                    beforeReset = { throw IOException("workspace unavailable") }
                    shouldThrow<IOException> { policy.applyRemoteSyncPolicy() }
                    beforeReset = null
                    policy.applyRemoteSyncPolicy()
                    assertCleared()
                    settings.gitRemoteUrl.first() shouldBe "https://example.com/repo.git"
                    read(CredentialField.GIT_TOKEN) shouldBe CredentialSecretReadResult.Present("password")
                }
            }
        }

        test("scp endpoints are removed without using their authority as credentials") {
            runTest {
                withSyncAccount {
                    for (remote in listOf("git@example.com:a.git", "example.com:a.git", "example.com:2222/a.git")) {
                        seedPendingWork()
                        settings.updateGitRemoteUrl(remote)
                        services.get<SyncPolicyRepository>().applyRemoteSyncPolicy()
                        settings.gitRemoteUrl.first() shouldBe null
                        read(CredentialField.GIT_TOKEN) shouldBe CredentialSecretReadResult.Missing
                        read(CredentialField.GIT_USERNAME) shouldBe CredentialSecretReadResult.Missing
                        assertCleared()
                    }
                }
            }
        }

        test("a clean url, a colon in a local path and an absent remote preserve existing sync state") {
            runTest {
                withSyncAccount {
                    for (remote in listOf(null, "relative/dir:repo.git", "https://example.com/repo.git")) {
                        settings.updateGitRemoteUrl(remote)
                        services.get<SyncPolicyRepository>().applyRemoteSyncPolicy()
                        settings.gitRemoteUrl.first() shouldBe remote
                        hasSyncState shouldBe true
                        read(CredentialField.GIT_TOKEN) shouldBe CredentialSecretReadResult.Missing
                        read(CredentialField.GIT_USERNAME) shouldBe CredentialSecretReadResult.Missing
                    }
                }
            }
        }
    }
}
