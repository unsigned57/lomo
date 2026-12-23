package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.withSyncAccount
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.SecuritySessionState
import com.lomo.domain.repository.AppConfigRepository
import com.lomo.domain.repository.SecuritySessionPolicy
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class SettingsRestoreSafetyTest : DataFunSpec() {
    init {
        test("given restore is cancelled inside the sensitive phase then no partial credential set survives") {
            runTest {
                val fixture = migrationStore()
                fixture.credentials.writeSecret(CredentialField.GIT_TOKEN, "old-git-token")
                fixture.credentials.writeSecret(CredentialField.GIT_USERNAME, "old-git-user")
                fixture.credentials.writeSecret(CredentialField.S3_ACCESS_KEY_ID, "old-s3-access")
                fixture.credentials.commitFailures += CancellationException("interrupted")

                shouldThrow<CancellationException> {
                    fixture.store.restore(
                        MigrationSettingsSnapshot(
                            preferences = fullValidPreferencePayload(),
                            sensitive =
                            mapOf(
                                SettingsKey.GIT_TOKEN to "new-git-token",
                                SettingsKey.GIT_USERNAME to "new-git-user",
                            ),
                        ),
                    )
                }

                // One atomic commit: the CE may precede or follow the whole batch, never split it.
                fixture.credentials.value(CredentialField.GIT_TOKEN) shouldBe "new-git-token"
                fixture.credentials.value(CredentialField.GIT_USERNAME) shouldBe "new-git-user"
                // The omission-clear rides the same unit: fields absent from the payload are
                // cleared in the same commit.
                fixture.credentials.value(CredentialField.S3_ACCESS_KEY_ID) shouldBe null
            }
        }

        test("given a clear-only restore is cancelled inside the sensitive phase then the clear is all-or-nothing") {
            runTest {
                val fixture = migrationStore()
                fixture.credentials.writeSecret(CredentialField.GIT_TOKEN, "old-git-token")
                fixture.credentials.writeSecret(CredentialField.GIT_USERNAME, "old-git-user")
                fixture.credentials.commitFailures += CancellationException("interrupted")

                shouldThrow<CancellationException> {
                    fixture.store.restore(
                        MigrationSettingsSnapshot(
                            preferences = fullValidPreferencePayload(),
                            sensitive = emptyMap(),
                        ),
                    )
                }

                fixture.credentials.value(CredentialField.GIT_TOKEN) shouldBe null
                fixture.credentials.value(CredentialField.GIT_USERNAME) shouldBe null
            }
        }

        test("a locked session preserves the current account, settings and queued work") {
            runTest {
                withSyncAccount {
                    credentials.writeSecret(CredentialField.GIT_TOKEN, "original")
                    services.get<AppConfigRepository>().setAppLockEnabled(true)
                    services.get<SecuritySessionPolicy>().current() shouldBe SecuritySessionState.Locked
                    val failure = shouldThrow<IllegalStateException> {
                        services.get<MigrationSettingsStore>().restore(
                            MigrationSettingsSnapshot(
                                preferences = fullValidPreferencePayload(),
                                sensitive = mapOf("gitToken" to "imported-token"),
                            ),
                        )
                    }
                    failure.message.orEmpty() shouldContain "read denied"
                    read(CredentialField.GIT_TOKEN) shouldBe CredentialSecretReadResult.Present("original")
                    settings.syncBackendType.first() shouldBe "none"
                    settings.appLockEnabled.first() shouldBe true
                    assertPreserved()
                }
            }
        }

        test("a stale plaintext copy cannot overwrite an existing WebDAV identity during export") {
            runTest {
                val fixture = migrationStore()
                fixture.credentials.writeSecret(CredentialField.WEBDAV_USERNAME, "current")
                fixture.dataStore.updateWebDavUsername("stale")
                fixture.store.snapshot().sensitive["webDavStoredUsername"] shouldBe "current"
                fixture.credentials.value(CredentialField.WEBDAV_USERNAME) shouldBe "current"
                fixture.dataStore.webDavUsername.first() shouldBe null
            }
        }

        test("an export denied access to credentials leaves both storage areas intact") {
            runTest {
                val fixture = migrationStore(LockedCredentialReadSessionPolicy)
                fixture.credentials.writeSecret(CredentialField.WEBDAV_USERNAME, "current")
                fixture.dataStore.updateWebDavUsername("stale")
                shouldThrow<IllegalStateException> { fixture.store.snapshot() }
                fixture.credentials.value(CredentialField.WEBDAV_USERNAME) shouldBe "current"
                fixture.dataStore.webDavUsername.first() shouldBe "stale"
            }
        }
    }
}
