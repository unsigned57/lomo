package com.lomo.data.reminder

import android.content.Intent
import com.lomo.data.testing.DataFunSpec
import io.kotest.matchers.shouldBe

class ReminderRescheduleBroadcastTest : DataFunSpec() {
    init {
        test("boot after unlock, app upgrades and clock changes require rebuilding alarms") {
            listOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIMEZONE_CHANGED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_DATE_CHANGED,
            ).forEach { action -> ReminderRescheduleBroadcast.accepts(action) shouldBe true }
        }

        test("a locked device or an unrelated broadcast cannot trigger maintenance") {
            listOf(Intent.ACTION_SCREEN_ON, Intent.ACTION_LOCKED_BOOT_COMPLETED, null).forEach { action ->
                ReminderRescheduleBroadcast.accepts(action) shouldBe false
            }
        }
    }
}
