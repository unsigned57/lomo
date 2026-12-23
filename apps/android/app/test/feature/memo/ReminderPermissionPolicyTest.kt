package com.lomo.app.feature.memo

import android.Manifest
import com.lomo.app.CapabilityRecoveryAction
import com.lomo.app.CapabilityRecoveryDecision
import com.lomo.app.CapabilitySettingsEntry
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class ReminderPermissionPolicyTest : AppFunSpec() {
    init {
        test("given pre Android 13 when notification permissions are requested then no runtime grant is required") {
            requiredReminderNotificationPermissions(sdkInt = 32) shouldBe emptyList()
        }

        test(
            "given Android 13 or newer when notification permissions are requested then catalog supplies POST_NOTIFICATIONS",
        ) {
            requiredReminderNotificationPermissions(sdkInt = 33) shouldBe
                listOf(Manifest.permission.POST_NOTIFICATIONS)
        }

        test("given notification permission results when evaluated then the catalog aggregation decides readiness") {
            val required = listOf(Manifest.permission.POST_NOTIFICATIONS)

            isReminderNotificationPermissionRequestGranted(
                requiredPermissions = required,
                permissionResults = mapOf(Manifest.permission.POST_NOTIFICATIONS to true),
                hasCurrentPermissions = false,
            ) shouldBe true

            isReminderNotificationPermissionRequestGranted(
                requiredPermissions = required,
                permissionResults = mapOf(Manifest.permission.POST_NOTIFICATIONS to false),
                hasCurrentPermissions = false,
            ) shouldBe false
        }

        test(
            "a denied notification request can be recovered in app settings",
        ) {
            reminderNotificationRecoveryAction(CapabilityRecoveryDecision.Denied) shouldBe
                CapabilityRecoveryAction.OpenAppSettings
            reminderNotificationRecoveryAction(CapabilityRecoveryDecision.PermanentlyDenied) shouldBe
                CapabilityRecoveryAction.OpenAppSettings
        }

        test(
            "exact alarm recovery opens the system alarm settings",
        ) {
            reminderExactAlarmRecoveryAction() shouldBe
                CapabilityRecoveryAction.OpenSettings(CapabilitySettingsEntry.ExactAlarmSettings)
        }

        test("given reminder recovery actions when executor runs then it dispatches to matching settings callback") {
            var appSettingsOpenCount = 0
            var exactAlarmSettingsOpenCount = 0
            val executor =
                ReminderCapabilityRecoveryExecutor(
                    onOpenAppSettings = { appSettingsOpenCount += 1 },
                    onOpenExactAlarmSettings = { exactAlarmSettingsOpenCount += 1 },
                )

            executor.execute(reminderNotificationRecoveryAction(CapabilityRecoveryDecision.Denied)) shouldBe true
            executor.execute(reminderExactAlarmRecoveryAction()) shouldBe true
            executor.execute(CapabilityRecoveryAction.RequestRuntimePermissions) shouldBe false

            appSettingsOpenCount shouldBe 1
            exactAlarmSettingsOpenCount shouldBe 1
        }
    }
}
