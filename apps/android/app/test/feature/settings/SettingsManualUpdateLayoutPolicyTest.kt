package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.AppUpdateInfo
import io.kotest.matchers.shouldBe

class SettingsManualUpdateLayoutPolicyTest : AppFunSpec() {
    init {
        test("manual update row keeps the same subtitle line reservation across states") {
            val states =
                listOf(
                    SettingsManualUpdateState.Idle,
                    SettingsManualUpdateState.Checking,
                    SettingsManualUpdateState.UpToDate,
                    SettingsManualUpdateState.UpdateAvailable(
                        dialogState =
                        AppUpdateInfo(
                            url = "https://example.com/releases/1.0.0",
                            version = "1.0.0",
                            releaseNotes = "notes",
                        ),
                    ),
                    SettingsManualUpdateState.Error("network timeout"),
                )

            val reservedLines = states.map(::manualUpdateSubtitleMinLines)

            (reservedLines) shouldBe (listOf(2, 2, 2, 2, 2))
        }
    }
}
