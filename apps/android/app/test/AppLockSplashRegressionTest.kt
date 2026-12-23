package com.lomo.app

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.SecuritySessionState
import io.kotest.matchers.shouldBe

class AppLockSplashRegressionTest : AppFunSpec() {
    init {
        test("given locked startup when memos are loading then the gate is visible behind the prompt") {
            shouldKeepMainSplashVisible(SecuritySessionState.Locked) shouldBe false
        }
        test("given unlocked startup when memos are loading then the app can draw") {
            shouldKeepMainSplashVisible(SecuritySessionState.LockOff) shouldBe false
            shouldKeepMainSplashVisible(SecuritySessionState.Unlocked) shouldBe false
        }
    }
}
