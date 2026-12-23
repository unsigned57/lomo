package com.lomo.app

import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.SecuritySessionState
import io.kotest.matchers.shouldBe

class AppLockPolicyTest : AppFunSpec() {
    init {
        test("gate is visible while the session is still unknown") {
            resolveAppLockGateVisible(SecuritySessionState.Unknown) shouldBe true
            resolveAppLockConfigLoading(SecuritySessionState.Unknown) shouldBe true
        }

        test("gate stays hidden when lock is off") {
            resolveAppLockGateVisible(SecuritySessionState.LockOff) shouldBe false
        }

        test("gate is visible when the session is locked") {
            resolveAppLockGateVisible(SecuritySessionState.Locked) shouldBe true
        }

        test("gate stays hidden after authentication") {
            resolveAppLockGateVisible(SecuritySessionState.Unlocked) shouldBe false
        }

        test("gate is visible when preference storage failed") {
            resolveAppLockGateVisible(SecuritySessionState.StorageFailure) shouldBe true
        }

        test("auto-unlock fires once when the session is locked") {
            shouldAutoRequestAppLockUnlock(
                session = SecuritySessionState.Locked,
                hasRequestedAutoUnlock = false,
                unlockPromptInProgress = false,
            ) shouldBe true
        }

        test("auto-unlock does not refire once a prompt has already been scheduled") {
            shouldAutoRequestAppLockUnlock(
                session = SecuritySessionState.Locked,
                hasRequestedAutoUnlock = true,
                unlockPromptInProgress = false,
            ) shouldBe false
        }

        test("auto-unlock does not refire while a prompt is still in flight") {
            shouldAutoRequestAppLockUnlock(
                session = SecuritySessionState.Locked,
                hasRequestedAutoUnlock = false,
                unlockPromptInProgress = true,
            ) shouldBe false
        }

        test("auto-unlock never fires when the session is unlocked") {
            shouldAutoRequestAppLockUnlock(
                session = SecuritySessionState.Unlocked,
                hasRequestedAutoUnlock = false,
                unlockPromptInProgress = false,
            ) shouldBe false
        }

        test("auto-unlock never fires for storage failure") {
            shouldAutoRequestAppLockUnlock(
                session = SecuritySessionState.StorageFailure,
                hasRequestedAutoUnlock = false,
                unlockPromptInProgress = false,
            ) shouldBe false
        }

        test("auto-unlock never fires while the session is unknown") {
            shouldAutoRequestAppLockUnlock(
                session = SecuritySessionState.Unknown,
                hasRequestedAutoUnlock = false,
                unlockPromptInProgress = false,
            ) shouldBe false
        }
    }
}
