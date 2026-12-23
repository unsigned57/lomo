package com.lomo.data.security

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.MemorySecureStringStore
import com.lomo.data.testing.fakes.memoryCredentials
import com.lomo.domain.model.CredentialField
import com.lomo.domain.model.CredentialProvider
import com.lomo.domain.model.CredentialReadAuthorization
import com.lomo.domain.model.CredentialSecretReadResult
import com.lomo.domain.model.StoredCredentialStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe

class CredentialStatusPolicyTest : DataFunSpec() {
    init {
        test("existing accounts and encryption settings survive an upgrade without re-entry") {
            val git = MemorySecureStringStore()
            val dav = MemorySecureStringStore()
            val s3 = MemorySecureStringStore()
            git.putString("github_pat", "pat")
            git.putString("git_username", "alice")
            dav.putString("webdav_username", "bob")
            dav.putString("webdav_password", " ")
            s3.putString("s3_access_key_id", "access")
            s3.putString("s3_secret_access_key", "secret")
            s3.putString("s3_session_token", "temporary")
            s3.putString("s3_encryption_password", "password")
            s3.putString("s3_encryption_password2", "salt")

            val credentials = memoryCredentials(git, dav, s3)
            suspend fun checkValue(field: CredentialField, expected: String) {
                credentials.readSecret(field, CredentialReadAuthorization.Authorized) shouldBe
                    CredentialSecretReadResult.Present(expected)
            }
            checkValue(CredentialField.GIT_TOKEN, "pat")
            checkValue(CredentialField.GIT_USERNAME, "alice")
            checkValue(CredentialField.WEBDAV_USERNAME, "bob")
            checkValue(CredentialField.S3_ACCESS_KEY_ID, "access")
            checkValue(CredentialField.S3_SECRET_ACCESS_KEY, "secret")
            checkValue(CredentialField.S3_SESSION_TOKEN, "temporary")
            checkValue(CredentialField.S3_ENCRYPTION_PASSWORD, "password")
            checkValue(CredentialField.S3_ENCRYPTION_PASSWORD2, "salt")
            val status = credentials.credentialState(CredentialProvider.WEBDAV)
            status.statusFor(CredentialField.WEBDAV_USERNAME) shouldBe StoredCredentialStatus.Present
            status.statusFor(CredentialField.WEBDAV_PASSWORD) shouldBe StoredCredentialStatus.Invalid
        }

        test("an unreadable identity blocks replacement without losing the old account") {
            val saved = MemorySecureStringStore()
            val credentials = memoryCredentials(
                s3Store = object : SecureStringStore by saved {
                    override fun readString(key: String): SecureStringReadResult =
                        SecureStringReadResult.Unreadable(IllegalStateException("locked"))
                },
            )
            credentials.writeSecret(CredentialField.S3_ACCESS_KEY_ID, "old")
            shouldThrow<SecureStringReadException> {
                credentials.updateIdentity(CredentialProvider.S3, "new") { error("account unavailable") }
            }
            memoryCredentials(s3Store = saved).readSecret(
                CredentialField.S3_ACCESS_KEY_ID,
                CredentialReadAuthorization.Authorized,
            ) shouldBe CredentialSecretReadResult.Present("old")
        }
    }
}
