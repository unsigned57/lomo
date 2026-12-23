package com.lomo.app.feature.memo

import android.Manifest
import android.location.Location
import android.location.LocationManager
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.TimeUnit

class MemoLocationPolicyTest : AppFunSpec() {
    init {
        test(
            "given enabled providers when fine permission is present then candidate list includes fused gps and network",
        ) {
            val enabled = setOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                "fused",
            )
            val candidates = resolveCandidateLocationProviders(
                enabledProviders = enabled,
                hasFinePermission = true,
                platformFusedProvider = "fused",
            )
            candidates shouldBe listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        }

        test("given no platform fused provider when a fused name is enabled then it is not a candidate") {
            val candidates = resolveCandidateLocationProviders(
                enabledProviders = setOf("fused", LocationManager.NETWORK_PROVIDER),
                hasFinePermission = true,
                platformFusedProvider = null,
            )
            candidates shouldBe listOf(LocationManager.NETWORK_PROVIDER)
        }

        test("given coarse permission only then gps is excluded from live providers") {
            val enabled = setOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
            )
            val candidates = resolveCandidateLocationProviders(
                enabledProviders = enabled,
                hasFinePermission = false,
                platformFusedProvider = null,
            )
            candidates shouldBe listOf(LocationManager.NETWORK_PROVIDER)
        }

        test("given location timestamps when evaluated then freshness and fallback windows are enforced") {
            val location = io.mockk.mockk<Location>()
            io.mockk.every { location.elapsedRealtimeNanos } returns 1_000_000_000L
            io.mockk.every { location.time } returns 0L

            // Exactly 30 seconds after fix
            val freshNanos = 1_000_000_000L + TimeUnit.SECONDS.toNanos(30)
            isLocationFresh(location, nowElapsedNanos = freshNanos) shouldBe true
            isLocationWithinFallbackMaxAge(location, nowElapsedNanos = freshNanos) shouldBe true

            // 10 minutes after fix: not fresh, but within fallback window (<= 2 hours)
            val fallbackNanos = 1_000_000_000L + TimeUnit.MINUTES.toNanos(10)
            isLocationFresh(location, nowElapsedNanos = fallbackNanos) shouldBe false
            isLocationWithinFallbackMaxAge(location, nowElapsedNanos = fallbackNanos) shouldBe true

            // 3 hours after fix: exceeds fallback window
            val expiredNanos = 1_000_000_000L + TimeUnit.HOURS.toNanos(3)
            isLocationFresh(location, nowElapsedNanos = expiredNanos) shouldBe false
            isLocationWithinFallbackMaxAge(location, nowElapsedNanos = expiredNanos) shouldBe false
        }

        test("given permission callback results then coordinate permission grant is decided") {
            isCoordinatePermissionGranted(
                permissionResults = mapOf(Manifest.permission.ACCESS_FINE_LOCATION to true),
                hasCurrentPermission = false,
            ) shouldBe true

            isCoordinatePermissionGranted(
                permissionResults = mapOf(Manifest.permission.ACCESS_COARSE_LOCATION to true),
                hasCurrentPermission = false,
            ) shouldBe true

            isCoordinatePermissionGranted(
                permissionResults = mapOf(
                    Manifest.permission.ACCESS_FINE_LOCATION to false,
                    Manifest.permission.ACCESS_COARSE_LOCATION to false,
                ),
                hasCurrentPermission = false,
            ) shouldBe false

            isCoordinatePermissionGranted(
                permissionResults = emptyMap<String, Boolean>(),
                hasCurrentPermission = true,
            ) shouldBe true
        }
    }
}
