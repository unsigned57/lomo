package com.lomo.app.feature.share

import com.lomo.app.CapabilityRecoveryAction
import com.lomo.app.CapabilityRecoveryDecision
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

private const val SDK_TIRAMISU = 33
private const val SDK_UPSIDE_DOWN_CAKE = 34
private const val SDK_VANILLA_ICE_CREAM = 35
private const val SDK_BAKLAVA = 36
private const val SDK_BAKLAVA_PLUS_ONE = 37

private val PermissionAlwaysRecognized: LanSharePermissionRecognizer = { true }
private val PermissionNeverRecognized: LanSharePermissionRecognizer = { false }

class LanShareNetworkPermissionPolicyTest : AppFunSpec() {
    init {
        test("API 32 requires no LAN share network permissions") {
            requiredLanShareNetworkPermissions(
                sdkInt = 32,
                isPermissionRecognized = PermissionAlwaysRecognized,
            ) shouldBe emptyList()
        }

        test("API 33 (Tiramisu) requires no LAN share runtime permission") {
            val permissions =
                requiredLanShareNetworkPermissions(
                    sdkInt = SDK_TIRAMISU,
                    isPermissionRecognized = PermissionAlwaysRecognized,
                )

            permissions shouldBe emptyList()
        }

        test("API 34 (UpsideDownCake) requires no LAN share runtime permission") {
            val permissions =
                requiredLanShareNetworkPermissions(
                    sdkInt = SDK_UPSIDE_DOWN_CAKE,
                    isPermissionRecognized = PermissionAlwaysRecognized,
                )

            permissions shouldBe emptyList()
        }

        test("API 35 (VanillaIceCream) requires no LAN share runtime permission") {
            val permissions =
                requiredLanShareNetworkPermissions(
                    sdkInt = SDK_VANILLA_ICE_CREAM,
                    isPermissionRecognized = PermissionAlwaysRecognized,
                )

            permissions shouldBe emptyList()
        }

        test("API 36 (Baklava) requests ACCESS_LOCAL_NETWORK only when system recognizes the permission") {
            val permissions =
                requiredLanShareNetworkPermissions(
                    sdkInt = SDK_BAKLAVA,
                    isPermissionRecognized = PermissionAlwaysRecognized,
                )

            permissions.shouldContainExactly(ACCESS_LOCAL_NETWORK_PERMISSION)
        }

        test("API 36 skips ACCESS_LOCAL_NETWORK when system does not recognize the permission") {
            val permissions =
                requiredLanShareNetworkPermissions(
                    sdkInt = SDK_BAKLAVA,
                    isPermissionRecognized = PermissionNeverRecognized,
                )

            permissions shouldBe emptyList()
        }

        test("API 37+ still gates ACCESS_LOCAL_NETWORK on system recognition") {
            val permissions =
                requiredLanShareNetworkPermissions(
                    sdkInt = SDK_BAKLAVA_PLUS_ONE,
                    isPermissionRecognized = PermissionAlwaysRecognized,
                )

            permissions.shouldContainExactly(ACCESS_LOCAL_NETWORK_PERMISSION)
        }

        test("required LAN share permissions are derived from the shared capability catalog") {
            val sdk36Permissions =
                lanShareNetworkPermissionPlan().requiredPermissions(
                    sdkInt = SDK_BAKLAVA,
                    isPermissionRecognized = PermissionAlwaysRecognized,
                )

            sdk36Permissions shouldContainExactly
                requiredLanShareNetworkPermissions(
                    sdkInt = SDK_BAKLAVA,
                    isPermissionRecognized = PermissionAlwaysRecognized,
                )
        }

        test("permission request is granted when all required permissions return true") {
            val required = listOf(ACCESS_LOCAL_NETWORK_PERMISSION)

            val granted = isLanSharePermissionRequestGranted(
                requiredPermissions = required,
                permissionResults = mapOf(ACCESS_LOCAL_NETWORK_PERMISSION to true),
                hasCurrentPermissions = false,
            )

            granted shouldBe true
        }

        test("permission request falls back to current grant state when callback misses entries") {
            val required = listOf(ACCESS_LOCAL_NETWORK_PERMISSION)

            val granted = isLanSharePermissionRequestGranted(
                requiredPermissions = required,
                permissionResults = emptyMap(),
                hasCurrentPermissions = true,
            )

            granted shouldBe true
        }

        test("permission request fails when a required permission is denied and OS doesn't already grant it") {
            val required = listOf(ACCESS_LOCAL_NETWORK_PERMISSION)

            val granted = isLanSharePermissionRequestGranted(
                requiredPermissions = required,
                permissionResults = mapOf(ACCESS_LOCAL_NETWORK_PERMISSION to false),
                hasCurrentPermissions = false,
            )

            granted shouldBe false
        }

        test("permission recovery opens app settings after denial and permanent denial") {
            val deniedRecovery = lanSharePermissionRecoveryAction(CapabilityRecoveryDecision.Denied)
            val permanentlyDeniedRecovery =
                lanSharePermissionRecoveryAction(CapabilityRecoveryDecision.PermanentlyDenied)

            deniedRecovery shouldBe CapabilityRecoveryAction.OpenAppSettings
            permanentlyDeniedRecovery shouldBe CapabilityRecoveryAction.OpenAppSettings
            canRetryLanSharePermissionRecovery() shouldBe true
        }

        test("LocalNetwork denied recovery executes the app settings callback") {
            var settingsOpenCount = 0
            val executor =
                CapabilityRecoveryExecutor(
                    onOpenAppSettings = { settingsOpenCount += 1 },
                )

            val executed =
                executor.execute(lanSharePermissionRecoveryAction(CapabilityRecoveryDecision.Denied))

            executed shouldBe true
            settingsOpenCount shouldBe 1
        }

        test("missing LocalNetwork fallback recovery does not execute app settings") {
            var settingsOpenCount = 0
            val executor =
                CapabilityRecoveryExecutor(
                    onOpenAppSettings = { settingsOpenCount += 1 },
                )

            val executed = executor.execute(null)

            executed shouldBe false
            settingsOpenCount shouldBe 0
        }
    }
}
