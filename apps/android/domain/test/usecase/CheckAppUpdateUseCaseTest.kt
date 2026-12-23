package com.lomo.domain.usecase

import com.lomo.domain.model.AppUpdateAssetCandidate
import com.lomo.domain.model.AppUpdateAssetUnsupportedReason
import com.lomo.domain.model.AppUpdateAssetVerification
import com.lomo.domain.model.AppUpdateCheckOutcome
import com.lomo.domain.model.AppUpdateFetchFailure
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.LatestAppRelease
import com.lomo.domain.testing.DomainFunSpec
import com.lomo.domain.testing.fakes.FakeAppRuntimeInfoRepository
import com.lomo.domain.testing.fakes.FakeAppUpdateRepository
import com.lomo.domain.testing.fakes.FakePreferencesRepository
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.runTest

class CheckAppUpdateUseCaseTest : DomainFunSpec() {
    private val preferences = FakePreferencesRepository()
    private val releases = FakeAppUpdateRepository()
    private val installed = FakeAppRuntimeInfoRepository("1.5.1", 43L)
    private val check = CheckAppUpdateUseCase(releases, installed, preferences)
    private val candidate = AppUpdateAssetCandidate(
        fileName = "lomo-v1.5.1-44.apk",
        downloadUrl = "https://example.com/lomo.apk",
        sizeBytes = 4_096L,
        verification = AppUpdateAssetVerification.Verified("com.lomo.app", "v1.5.1", 44L),
    )
    private val notes = "[FORCE_UPDATE]\r\n" + "A".repeat(3_500)
    private val release = LatestAppRelease(
        tagName = "v1.5.1",
        htmlUrl = "https://example.com/releases/1.5.1",
        body = notes,
        assetCandidates = listOf(candidate),
    )

    init {
        beforeTest { preferences.setCheckUpdatesOnStartup(true) }

        test("disabling startup checks prevents network access without disabling manual updates") {
            runTest {
                preferences.setCheckUpdatesOnStartup(false)
                releases.latestRelease = release
                check.onStartup() shouldBe AppUpdateCheckOutcome.UpToDate
                releases.fetchLatestReleaseCallCount shouldBe 0
                installed.getCurrentVersionNameCallCount shouldBe 0
                installed.getCurrentVersionCodeCallCount shouldBe 0
                check().shouldBeInstanceOf<AppUpdateCheckOutcome.Available>()
            }
        }

        test("startup and manual checks select the verified upgrade and preserve its metadata and raw notes") {
            runTest {
                val wrongPackage = candidate.copy(
                    fileName = "different.apk",
                    verification = AppUpdateAssetVerification.Unsupported(
                        AppUpdateAssetUnsupportedReason.WRONG_PACKAGE,
                    ),
                )
                releases.latestRelease = release.copy(assetCandidates = listOf(wrongPackage, candidate))
                val available = AppUpdateCheckOutcome.Available(
                    AppUpdateInfo(
                        url = release.htmlUrl,
                        version = "1.5.1",
                        releaseNotes = notes,
                        apkDownloadUrl = "https://example.com/lomo.apk",
                        apkFileName = "lomo-v1.5.1-44.apk",
                        apkSizeBytes = 4_096L,
                        expectedPackageName = "com.lomo.app",
                        expectedVersionName = "1.5.1",
                        expectedVersionCode = 44L,
                    ),
                )
                check.onStartup() shouldBe available
                check() shouldBe available
            }
        }

        test("unverified, mismatched, missing and unusable APKs cannot be offered as updates") {
            runTest {
                val wrong = candidate.copy(
                    verification = AppUpdateAssetVerification.Unsupported(
                        AppUpdateAssetUnsupportedReason.WRONG_PACKAGE,
                    ),
                )
                val mismatch = candidate.copy(
                    verification = AppUpdateAssetVerification.Verified("com.lomo.app", "1.9.0", 44L),
                )
                for (assets in listOf(
                    emptyList(),
                    listOf(wrong, mismatch),
                    listOf(candidate.copy(downloadUrl = null), candidate.copy(fileName = "lomo.zip")),
                )) {
                    releases.latestRelease = release.copy(assetCandidates = assets)
                    check() shouldBe AppUpdateCheckOutcome.UpToDate
                    check.onStartup() shouldBe AppUpdateCheckOutcome.UpToDate
                }
            }
        }

        test("a newer tag or a force marker cannot override a missing, equal or lower build number") {
            runTest {
                for (number in listOf(null, 42L, 43L)) {
                    val apk = candidate.copy(
                        verification = AppUpdateAssetVerification.Verified("com.lomo.app", "1.6.0", number),
                    )
                    releases.latestRelease = release.copy(tagName = "v1.6.0", assetCandidates = listOf(apk))
                    check.onStartup() shouldBe AppUpdateCheckOutcome.UpToDate
                    check() shouldBe AppUpdateCheckOutcome.UpToDate
                }
                check.preview().shouldBeInstanceOf<AppUpdateCheckOutcome.Available>().update.version shouldBe "1.6.0"
            }
        }

        test("without an installed build number only a newer display version qualifies") {
            runTest {
                installed.currentVersionCode = null
                val verified = AppUpdateAssetVerification.Verified("com.lomo.app", "v1.5.1")
                releases.latestRelease = release.copy(assetCandidates = listOf(candidate.copy(verification = verified)))
                for (name in listOf("1.5.1", "1.5.2", "2.0.0")) {
                    installed.currentVersionName = name
                    check() shouldBe AppUpdateCheckOutcome.UpToDate
                }
                installed.currentVersionName = "1.5.0-debug"
                val update = check().shouldBeInstanceOf<AppUpdateCheckOutcome.Available>().update
                update.version shouldBe "1.5.1"
                update.apkDownloadUrl shouldBe candidate.downloadUrl
            }
        }

        test("fetch failures stay distinguishable from an up to date installation") {
            runTest {
                for (failure in listOf(
                    AppUpdateFetchFailure.Network("airplane mode"),
                    AppUpdateFetchFailure.Http(403, "rate limited"),
                    AppUpdateFetchFailure.MalformedResponse("invalid JSON"),
                )) {
                    releases.fetchFailure = failure
                    val expected = AppUpdateCheckOutcome.Failed(failure)
                    check() shouldBe expected
                    check.onStartup() shouldBe expected
                    check.preview() shouldBe expected
                }
            }
        }
    }
}
