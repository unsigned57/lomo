package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe

class SecuritySessionTest : DomainFunSpec() {
    init {
        test("given unread preference when queried then unknown denies credential reads") {
            val snapshot = SecuritySessionSnapshot()

            snapshot.state shouldBe SecuritySessionState.Unknown
            snapshot.state.credentialAuthorization() shouldBe
                CredentialReadAuthorization.Denied(CredentialReadDenialReason.SecuritySessionLocked)
            snapshot.state.allowsCredentialRead() shouldBe false
            snapshot.state.showsLockGate() shouldBe true
            snapshot.state.obscuresRecents() shouldBe false
        }

        test("given unreadable preference when applied then storage failure does not authorize") {
            val snapshot =
                SecuritySessionSnapshot().apply(
                    SecuritySessionEvent.PreferenceRead(AppLockPreference.Unreadable),
                )

            snapshot.state shouldBe SecuritySessionState.StorageFailure
            snapshot.state.credentialAuthorization() shouldBe
                CredentialReadAuthorization.Denied(CredentialReadDenialReason.PreferenceUnreadable)
            snapshot.state.showsLockGate() shouldBe true
            snapshot.state.obscuresRecents() shouldBe true
        }

        test("given disabled preference when applied then lock-off authorizes without biometric") {
            val snapshot =
                SecuritySessionSnapshot().apply(
                    SecuritySessionEvent.PreferenceRead(AppLockPreference.Disabled),
                )

            snapshot.state shouldBe SecuritySessionState.LockOff
            snapshot.state.credentialAuthorization() shouldBe CredentialReadAuthorization.Authorized
            snapshot.state.showsLockGate() shouldBe false
            snapshot.state.obscuresRecents() shouldBe false
        }

        test("given enabled preference from unknown when applied then session is locked") {
            val snapshot =
                SecuritySessionSnapshot().apply(
                    SecuritySessionEvent.PreferenceRead(AppLockPreference.Enabled),
                )

            snapshot.state shouldBe SecuritySessionState.Locked
            snapshot.state.credentialAuthorization() shouldBe
                CredentialReadAuthorization.Denied(CredentialReadDenialReason.SecuritySessionLocked)
        }

        test("given lock enabled from a lock-off session when applied then session locks until authenticated") {
            val snapshot =
                SecuritySessionSnapshot()
                    .apply(SecuritySessionEvent.PreferenceRead(AppLockPreference.Disabled))
                    .apply(SecuritySessionEvent.PreferenceRead(AppLockPreference.Enabled))

            snapshot.state shouldBe SecuritySessionState.Locked
            snapshot.state.credentialAuthorization() shouldBe
                CredentialReadAuthorization.Denied(CredentialReadDenialReason.SecuritySessionLocked)
        }

        test("given enabled preference arriving while already unlocked when applied then authentication is kept") {
            val snapshot =
                SecuritySessionSnapshot()
                    .apply(SecuritySessionEvent.PreferenceRead(AppLockPreference.Enabled))
                    .apply(SecuritySessionEvent.Authenticated)
                    .apply(SecuritySessionEvent.PreferenceRead(AppLockPreference.Enabled))

            snapshot.state shouldBe SecuritySessionState.Unlocked
            snapshot.state.credentialAuthorization() shouldBe CredentialReadAuthorization.Authorized
        }

        test("given locked session when authenticated then unlocked and backgrounding locks again") {
            val locked =
                SecuritySessionSnapshot().apply(
                    SecuritySessionEvent.PreferenceRead(AppLockPreference.Enabled),
                )
            val unlocked = locked.apply(SecuritySessionEvent.Authenticated)
            val backgrounded = unlocked.apply(SecuritySessionEvent.Backgrounded)

            unlocked.state shouldBe SecuritySessionState.Unlocked
            unlocked.state.obscuresRecents() shouldBe true
            backgrounded.state shouldBe SecuritySessionState.Locked
        }

        test("given lock-off when backgrounded then session stays lock-off") {
            val snapshot =
                SecuritySessionSnapshot()
                    .apply(SecuritySessionEvent.PreferenceRead(AppLockPreference.Disabled))
                    .apply(SecuritySessionEvent.Backgrounded)

            snapshot.state shouldBe SecuritySessionState.LockOff
            snapshot.state.credentialAuthorization() shouldBe CredentialReadAuthorization.Authorized
        }

        test("given storage failure recovered to disabled when applied then lock-off authorizes") {
            val snapshot =
                SecuritySessionSnapshot()
                    .apply(SecuritySessionEvent.PreferenceRead(AppLockPreference.Unreadable))
                    .apply(SecuritySessionEvent.PreferenceRead(AppLockPreference.Disabled))

            snapshot.state shouldBe SecuritySessionState.LockOff
            snapshot.state.credentialAuthorization() shouldBe CredentialReadAuthorization.Authorized
        }
    }
}
