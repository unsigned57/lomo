package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.AppUpdateInfo
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class AppUpdateDownloadedApkMetadataVerificationTest : DataFunSpec() {
    init {
        test("given wrong package metadata when verifying downloaded apk then install is rejected") {
            val result =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata().copy(packageName = "com.example.other"),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )

            result.shouldBeInvalid(MISMATCH_MESSAGE)
        }

        test("given wrong version name metadata when verifying downloaded apk then install is rejected") {
            val result =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata().copy(versionName = "1.5.0"),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )

            result.shouldBeInvalid(MISMATCH_MESSAGE)
        }

        test("given wrong version code metadata when verifying downloaded apk then install is rejected") {
            val result =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata().copy(versionCode = 43L),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )

            result.shouldBeInvalid(MISMATCH_MESSAGE)
        }

        test(
            "given missing expected package or version metadata when verifying downloaded apk then install is rejected",
        ) {
            val missingPackage =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata(),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(expectedPackageName = null),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )
            val missingVersionName =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata(),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(expectedVersionName = null),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )

            assertSoftly {
                missingPackage.shouldBeInvalid(METADATA_UNAVAILABLE_MESSAGE)
                missingVersionName.shouldBeInvalid(METADATA_UNAVAILABLE_MESSAGE)
            }
        }

        test("given signer mismatch when verifying downloaded apk then install is rejected") {
            val result =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata(signerDigests = setOf("debug-signer")),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )

            result.shouldBeInvalid(MISMATCH_MESSAGE)
        }

        test("given missing archive or installed signer when verifying downloaded apk then install is rejected") {
            val missingArchiveSigner =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata(signerDigests = emptySet()),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )
            val missingInstalledSigner =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata(),
                    installedSignerDigests = emptySet(),
                    updateInfo = expectedUpdateInfo(),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )

            assertSoftly {
                missingArchiveSigner.shouldBeInvalid(MISMATCH_MESSAGE)
                missingInstalledSigner.shouldBeInvalid(MISMATCH_MESSAGE)
            }
        }

        test("given matching metadata and signer when verifying downloaded apk then install is accepted") {
            val result =
                verifyDownloadedApkMetadata(
                    metadata = matchingMetadata(),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    updateInfo = expectedUpdateInfo(),
                    invalidApkMessage = INVALID_APK_MESSAGE,
                    metadataUnavailableMessage = METADATA_UNAVAILABLE_MESSAGE,
                    mismatchMessage = MISMATCH_MESSAGE,
                )

            val valid = result.shouldBeInstanceOf<DownloadedApkVerificationResult.Valid>()
            valid.metadata shouldBe VerifiedAppUpdatePackageMetadata(
                packageName = "com.lomo.app",
                versionName = "1.6.0",
                versionCode = 44L,
                signerCertificateSha256Digests = setOf(RELEASE_SIGNER_DIGEST),
            )
        }

        test("signer policy accepts only non-empty matching digest sets") {
            assertSoftly {
                AppUpdateApkSignerPolicy.isSignedByInstalledAppSigner(
                    archiveSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                ) shouldBe true
                AppUpdateApkSignerPolicy.isSignedByInstalledAppSigner(
                    archiveSignerDigests = setOf("debug-signer"),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                ) shouldBe false
                AppUpdateApkSignerPolicy.isSignedByInstalledAppSigner(
                    archiveSignerDigests = emptySet(),
                    installedSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                ) shouldBe false
                AppUpdateApkSignerPolicy.isSignedByInstalledAppSigner(
                    archiveSignerDigests = setOf(RELEASE_SIGNER_DIGEST),
                    installedSignerDigests = emptySet(),
                ) shouldBe false
            }
        }
    }
}

private fun DownloadedApkVerificationResult.shouldBeInvalid(message: String) {
    val invalid = shouldBeInstanceOf<DownloadedApkVerificationResult.Invalid>()
    invalid.message shouldBe message
}

private fun matchingMetadata(signerDigests: Set<String> = setOf(RELEASE_SIGNER_DIGEST)): DownloadedApkMetadata =
    DownloadedApkMetadata(
        packageName = "com.lomo.app",
        versionName = "1.6.0",
        versionCode = 44L,
        signerCertificateSha256Digests = signerDigests,
    )

private fun expectedUpdateInfo(
    expectedPackageName: String? = "com.lomo.app",
    expectedVersionName: String? = "1.6.0",
    expectedVersionCode: Long? = 44L,
): AppUpdateInfo = AppUpdateInfo(
    url = "https://example.com/releases/1.6.0",
    version = "1.6.0",
    releaseNotes = "Release notes",
    apkDownloadUrl = "https://example.com/assets/lomo-v1.6.0-vc44.apk",
    apkFileName = "lomo-v1.6.0-vc44.apk",
    apkSizeBytes = 4_096L,
    expectedPackageName = expectedPackageName,
    expectedVersionName = expectedVersionName,
    expectedVersionCode = expectedVersionCode,
)

private const val RELEASE_SIGNER_DIGEST = "release-signer"
private const val INVALID_APK_MESSAGE = "Invalid APK"
private const val METADATA_UNAVAILABLE_MESSAGE = "Missing APK metadata"
private const val MISMATCH_MESSAGE = "APK metadata mismatch"
