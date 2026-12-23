package com.lomo.data.security

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.MemorySecureStringStore
import com.lomo.data.testing.fakes.memoryCredentials
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.CredentialReadAuthorization
import com.lomo.domain.model.CredentialReadDenialReason
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.StoredCredentialStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

class UnifiedCredentialRepositoryTest : DataFunSpec() {
    init {
        test("given unreadable provider secret when state is requested then unreadable remains visible") {
            val store = object : SecureStringStore by MemorySecureStringStore() {
                override fun readString(key: String): SecureStringReadResult =
                    SecureStringReadResult.Unreadable(IllegalStateException("locked"))
            }
            val repository = memoryCredentials(s3Store = store)
            repository.credentialState(CredentialProvider.S3).healthStatus shouldBe StoredCredentialStatus.Unreadable
            repository.readSecret(
                CredentialField.S3_SECRET_ACCESS_KEY,
                CredentialReadAuthorization.Authorized,
            ) shouldBe CredentialSecretReadResult.Unreadable
        }

        test("a failed batch exposes the saved prefix to readers and active observers") {
            runTest {
                val retained = MemorySecureStringStore()
                val interrupted = object : SecureStringStore by retained {
                    override fun putString(key: String, value: String?) {
                        if (value == "rejected") error("secure storage write denied")
                        retained.putString(key, value)
                    }
                }
                val credentials = memoryCredentials(s3Store = interrupted)
                val statuses = mutableListOf<StoredCredentialStatus>()
                val saved = CredentialField.S3_ACCESS_KEY_ID
                val rejected = CredentialField.S3_SECRET_ACCESS_KEY
                val later = CredentialField.S3_SESSION_TOKEN
                val observer = backgroundScope.launch {
                    credentials.observeCredentialState(CredentialProvider.S3).collect {
                        statuses += it.statusFor(saved)
                    }
                }
                testScheduler.runCurrent()
                statuses.last() shouldBe StoredCredentialStatus.Missing
                shouldThrow<IllegalStateException> {
                    credentials.writeSecrets(linkedMapOf(saved to "access", rejected to "rejected", later to "token"))
                }
                testScheduler.runCurrent()
                val reopened = memoryCredentials(s3Store = retained)
                val allowed = CredentialReadAuthorization.Authorized
                reopened.readSecret(saved, allowed) shouldBe CredentialSecretReadResult.Present("access")
                reopened.readSecret(rejected, allowed) shouldBe CredentialSecretReadResult.Missing
                reopened.readSecret(later, allowed) shouldBe CredentialSecretReadResult.Missing
                statuses.last() shouldBe StoredCredentialStatus.Present
                observer.cancel()
            }
        }

        test("a locked session cannot read a configured credential") {
            val repository = memoryCredentials()
            repository.writeSecret(CredentialField.GIT_TOKEN, "secret")
            repository.readSecret(
                field = CredentialField.GIT_TOKEN,
                authorization =
                CredentialReadAuthorization.Denied(
                    CredentialReadDenialReason.SecuritySessionLocked,
                ),
            ) shouldBe CredentialSecretReadResult.Unauthorized(CredentialReadDenialReason.SecuritySessionLocked)
        }

        test("a credential saved while the first status is displayed reaches that observer") {
            runTest {
                val credentials = memoryCredentials(gitStore = MemorySecureStringStore())
                val statuses = mutableListOf<StoredCredentialStatus>()
                withTimeout(1_000) {
                    credentials.observeCredentialState(CredentialProvider.GIT).take(2).collect { state ->
                        statuses += state.statusFor(CredentialField.GIT_TOKEN)
                        if (statuses.size == 1) credentials.writeSecret(CredentialField.GIT_TOKEN, "new")
                    }
                }
                statuses shouldBe listOf(StoredCredentialStatus.Missing, StoredCredentialStatus.Present)
            }
        }

        test("all configured fields keep exact bytes, reopen, and clear independently") {
            runTest {
                val git = MemorySecureStringStore()
                val dav = MemorySecureStringStore()
                val s3 = MemorySecureStringStore()
                val original = memoryCredentials(git, dav, s3)
                val values = CredentialField.entries.associateWith { field ->
                    if (field == CredentialField.WEBDAV_PASSWORD) "  pass phrase  " else "value-" + field.name
                }
                original.writeSecrets(values)
                val restored = memoryCredentials(git, dav, s3)
                for ((field, value) in values) {
                    restored.credentialState(field.provider).statusFor(field) shouldBe StoredCredentialStatus.Present
                    restored.readSecret(field, CredentialReadAuthorization.Authorized) shouldBe
                        CredentialSecretReadResult.Present(value)
                    restored.writeSecret(field, null)
                    restored.credentialState(field.provider).statusFor(field) shouldBe StoredCredentialStatus.Missing
                    restored.readSecret(field, CredentialReadAuthorization.Authorized) shouldBe
                        CredentialSecretReadResult.Missing
                }
            }
        }
    }
}
