package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe

class CredentialStateTest : DomainFunSpec() {
    init {
        test("only a present credential can be used for sync") {
            StoredCredentialStatus.entries.filter { it.isConfigured } shouldBe listOf(StoredCredentialStatus.Present)
        }

        test("given provider credential state when any required field is unavailable then provider is not configured") {
            val state =
                CredentialState(
                    provider = CredentialProvider.WEBDAV,
                    fields =
                    listOf(
                        CredentialFieldState(CredentialField.WEBDAV_USERNAME, StoredCredentialStatus.Present),
                        CredentialFieldState(CredentialField.WEBDAV_PASSWORD, StoredCredentialStatus.Unreadable),
                    ),
                )

            state.status shouldBe StoredCredentialStatus.Unreadable
            state.isConfigured.shouldBeFalse()
        }

        test(
            "given optional s3 stored secret is unreadable when status is queried then readiness remains present but health is unreadable",
        ) {
            val state =
                CredentialState(
                    provider = CredentialProvider.S3,
                    fields =
                    listOf(
                        CredentialFieldState(CredentialField.S3_ACCESS_KEY_ID, StoredCredentialStatus.Present),
                        CredentialFieldState(CredentialField.S3_SECRET_ACCESS_KEY, StoredCredentialStatus.Present),
                        CredentialFieldState(CredentialField.S3_SESSION_TOKEN, StoredCredentialStatus.Unreadable),
                        CredentialFieldState(
                            CredentialField.S3_ENCRYPTION_PASSWORD,
                            StoredCredentialStatus.Missing,
                        ),
                        CredentialFieldState(
                            CredentialField.S3_ENCRYPTION_PASSWORD2,
                            StoredCredentialStatus.Missing,
                        ),
                    ),
                )

            state.readinessStatus shouldBe StoredCredentialStatus.Present
            state.healthStatus shouldBe StoredCredentialStatus.Unreadable
            state.status shouldBe StoredCredentialStatus.Unreadable
            state.isConfigured.shouldBeTrue()
        }

        test("given credential fields when classified then username and access key id are identity credentials") {
            CredentialField.WEBDAV_USERNAME.provider shouldBe CredentialProvider.WEBDAV
            CredentialField.S3_ACCESS_KEY_ID.provider shouldBe CredentialProvider.S3
            CredentialProvider.WEBDAV.identityField() shouldBe CredentialField.WEBDAV_USERNAME
            CredentialProvider.S3.identityField() shouldBe CredentialField.S3_ACCESS_KEY_ID
            CredentialProvider.GIT.identityField() shouldBe CredentialField.GIT_USERNAME
            CredentialProvider.WEBDAV.secretField() shouldBe CredentialField.WEBDAV_PASSWORD
            CredentialProvider.S3.secretField() shouldBe CredentialField.S3_SECRET_ACCESS_KEY
            CredentialProvider.GIT.secretField() shouldBe CredentialField.GIT_TOKEN
        }
    }
}
