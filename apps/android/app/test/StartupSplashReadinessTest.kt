package com.lomo.app

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.SecuritySessionState
import io.kotest.matchers.shouldBe

class StartupSplashReadinessTest : AppFunSpec() {
    init {
        test("given known security when workspace is still loading then draw the app") {
            listOf(
                SecuritySessionState.LockOff,
                SecuritySessionState.Unlocked,
                SecuritySessionState.Locked,
                SecuritySessionState.StorageFailure,
            ).forEach { session ->
                shouldKeepMainSplashVisible(session) shouldBe false
            }
        }
        test("given unknown security when the list is ready then wait for the privacy decision") {
            shouldKeepMainSplashVisible(SecuritySessionState.Unknown) shouldBe true
        }
    }
}
