package com.lomo.app.feature.settings

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe

class SettingsSyncInboxSectionPolicyTest : AppFunSpec() {
    init {
        test("collapsed section stays interactive when sync inbox is disabled") {
            val policy = SyncInboxSectionPolicies.resolve(enabled = false)

            ((policy.showSectionHeader)) shouldBe true
            ((policy.headerInteractive)) shouldBe true
            ((policy.showDirectoryPreference)) shouldBe false
        }

        test("expanded section shows directory preference when sync inbox is enabled") {
            val policy = SyncInboxSectionPolicies.resolve(enabled = true)

            ((policy.showSectionHeader)) shouldBe true
            ((policy.headerInteractive)) shouldBe true
            ((policy.showDirectoryPreference)) shouldBe true
        }
    }
}
