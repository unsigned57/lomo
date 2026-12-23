package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.AppUpdateAssetUnsupportedReason
import com.lomo.domain.model.AppUpdateAssetVerification
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class AppUpdateReleaseParsingTest : DataFunSpec() {
    init {
        test(
            "given current release apk asset without custom fields when parsing release then verified candidate is emitted",
        ) {
            val response =
                """
                {
                  "tag_name": "v1.5.1",
                  "html_url": "https://example.com/releases/1.5.1",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "lomo-v1.5.1.apk",
                      "browser_download_url": "https://example.com/assets/lomo-v1.5.1.apk",
                      "size": 4096
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            assertSoftly(release) {
                apkDownloadUrl shouldBe "https://example.com/assets/lomo-v1.5.1.apk"
                apkFileName shouldBe "lomo-v1.5.1.apk"
                apkSizeBytes shouldBe 4_096L
            }
            release.assetCandidates shouldHaveSize 1
            assertSoftly(release.assetCandidates.single()) {
                fileName shouldBe "lomo-v1.5.1.apk"
                downloadUrl shouldBe "https://example.com/assets/lomo-v1.5.1.apk"
                verification shouldBe
                    AppUpdateAssetVerification.Verified(
                        packageName = "com.lomo.app",
                        versionName = "1.5.1",
                        versionCode = null,
                    )
            }
        }

        test(
            "given version-code release apk asset without custom fields when parsing release then version code is derived from file name",
        ) {
            val response =
                """
                {
                  "tag_name": "v1.5.1",
                  "html_url": "https://example.com/releases/1.5.1",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "lomo-v1.5.1-vc44.apk",
                      "browser_download_url": "https://example.com/assets/lomo-v1.5.1-vc44.apk",
                      "size": 4096
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            release.assetCandidates shouldHaveSize 1
            release.assetCandidates.single().verification shouldBe
                AppUpdateAssetVerification.Verified(
                    packageName = "com.lomo.app",
                    versionName = "1.5.1",
                    versionCode = 44L,
                )
        }

        test(
            "given unsupported first apk and verified later apk when parsing release then verified candidate metadata is preserved",
        ) {
            val response =
                """
                {
                  "tag_name": "v1.2.0",
                  "html_url": "https://example.com/releases/1.2.0",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "release-notes.txt",
                      "browser_download_url": "https://example.com/assets/release-notes.txt",
                      "size": 128
                    },
                    {
                      "name": "other-app-v1.2.0.apk",
                      "browser_download_url": "https://example.com/assets/other-app-v1.2.0.apk",
                      "size": 2048,
                      "lomo_package_name": "com.example.other",
                      "lomo_version_name": "1.2.0",
                      "lomo_version_code": 120
                    },
                    {
                      "name": "lomo-v1.2.0-vc120.apk",
                      "browser_download_url": "https://example.com/assets/lomo-v1.2.0-vc120.apk",
                      "size": 4096
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            assertSoftly(release) {
                tagName shouldBe "v1.2.0"
                htmlUrl shouldBe "https://example.com/releases/1.2.0"
                body shouldBe "Release notes"
                apkDownloadUrl shouldBe "https://example.com/assets/lomo-v1.2.0-vc120.apk"
                apkFileName shouldBe "lomo-v1.2.0-vc120.apk"
                apkSizeBytes shouldBe 4_096L
            }
            release.assetCandidates shouldHaveSize 2
            release.assetCandidates[0].verification shouldBe
                AppUpdateAssetVerification.Unsupported(AppUpdateAssetUnsupportedReason.WRONG_PACKAGE)
            assertSoftly(release.assetCandidates[1]) {
                fileName shouldBe "lomo-v1.2.0-vc120.apk"
                downloadUrl shouldBe "https://example.com/assets/lomo-v1.2.0-vc120.apk"
                sizeBytes shouldBe 4_096L
                verification shouldBe
                    AppUpdateAssetVerification.Verified(
                        packageName = "com.lomo.app",
                        versionName = "1.2.0",
                        versionCode = 120,
                    )
            }
        }

        test(
            "given apk asset without package metadata when parsing release then candidate is unsupported and not installable",
        ) {
            val response =
                """
                {
                  "tag_name": "v1.2.0",
                  "html_url": "https://example.com/releases/1.2.0",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "lomo-v.apk",
                      "browser_download_url": "https://example.com/assets/lomo-v.apk",
                      "size": 4096
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            release.apkDownloadUrl.shouldBeNull()
            release.apkFileName.shouldBeNull()
            release.apkSizeBytes.shouldBeNull()
            release.assetCandidates shouldHaveSize 1
            release.assetCandidates.single().verification shouldBe
                AppUpdateAssetVerification.Unsupported(AppUpdateAssetUnsupportedReason.METADATA_UNAVAILABLE)
        }

        test("given apk asset without download url when parsing release then candidate is unsupported") {
            val response =
                """
                {
                  "tag_name": "v1.2.0",
                  "html_url": "https://example.com/releases/1.2.0",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "lomo-v1.2.0.apk",
                      "size": 4096,
                      "lomo_package_name": "com.lomo.app",
                      "lomo_version_name": "1.2.0",
                      "lomo_version_code": 120
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            release.apkDownloadUrl.shouldBeNull()
            release.assetCandidates shouldHaveSize 1
            assertSoftly(release.assetCandidates.single()) {
                downloadUrl.shouldBeNull()
                verification shouldBe
                    AppUpdateAssetVerification.Unsupported(AppUpdateAssetUnsupportedReason.DOWNLOAD_URL_MISSING)
            }
        }

        test("given apk asset with wrong package metadata when parsing release then candidate is unsupported") {
            val response =
                """
                {
                  "tag_name": "v1.2.0",
                  "html_url": "https://example.com/releases/1.2.0",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "other-app-v1.2.0.apk",
                      "browser_download_url": "https://example.com/assets/other-app-v1.2.0.apk",
                      "size": 4096,
                      "lomo_package_name": "com.example.other",
                      "lomo_version_name": "1.2.0",
                      "lomo_version_code": 120
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            release.apkDownloadUrl.shouldBeNull()
            release.assetCandidates shouldHaveSize 1
            release.assetCandidates.single().verification shouldBe
                AppUpdateAssetVerification.Unsupported(AppUpdateAssetUnsupportedReason.WRONG_PACKAGE)
        }

        test("given apk asset with wrong version metadata when parsing release then candidate is unsupported") {
            val response =
                """
                {
                  "tag_name": "v1.2.0",
                  "html_url": "https://example.com/releases/1.2.0",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "lomo-v1.1.0.apk",
                      "browser_download_url": "https://example.com/assets/lomo-v1.1.0.apk",
                      "size": 4096,
                      "lomo_package_name": "com.lomo.app",
                      "lomo_version_name": "1.1.0",
                      "lomo_version_code": 110
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            release.apkDownloadUrl.shouldBeNull()
            release.assetCandidates shouldHaveSize 1
            release.assetCandidates.single().verification shouldBe
                AppUpdateAssetVerification.Unsupported(AppUpdateAssetUnsupportedReason.VERSION_MISMATCH)
        }

        test("given release without apk assets when parsing release then no candidates are returned") {
            val response =
                """
                {
                  "tag_name": "v1.2.0",
                  "html_url": "https://example.com/releases/1.2.0",
                  "body": "Release notes",
                  "assets": [
                    {
                      "name": "release-notes.txt",
                      "browser_download_url": "https://example.com/assets/release-notes.txt",
                      "size": 128
                    }
                  ]
                }
                """.trimIndent()

            val release = parseLatestReleaseResponse(response)

            release.apkDownloadUrl.shouldBeNull()
            release.apkFileName.shouldBeNull()
            release.apkSizeBytes.shouldBeNull()
            release.assetCandidates shouldBe emptyList()
        }
    }
}
