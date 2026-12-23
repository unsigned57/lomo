package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.GitSyncErrorCode
import io.kotest.assertions.fail
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class SettingsSyncCoordinatorSupportTest : AppFunSpec() {
    init {
        test("runSettingsOperation returns specific mapped error before fallback message") {
            runTest {
                val result =
                    runSettingsOperation(
                        fallbackMessage = "fallback",
                        specificError = { SettingsOperationError.GitSync(GitSyncErrorCode.UNKNOWN, it.message) },
                        action = { throw IllegalStateException("boom") },
                    )

                (result) shouldBe (
                    SettingsOperationError.GitSync(
                        code = GitSyncErrorCode.UNKNOWN,
                        detail = "boom",
                    )
                    )
            }
        }

        test("runSettingsOperation rethrows cancellation") {
            runTest {
                try {
                    runSettingsOperation(
                        fallbackMessage = "fallback",
                        specificError = { null },
                        action = { throw CancellationException("stop") },
                    )
                    fail("Expected CancellationException")
                } catch (error: CancellationException) {
                    (error.message) shouldBe ("stop")
                }
            }
        }
    }
}
