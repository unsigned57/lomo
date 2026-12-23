package com.lomo.data.reminder

import android.app.PendingIntent
import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlin.io.path.createTempDirectory

private class RecordingAlarmPort(private val canExact: Boolean) : AlarmSchedulePort {
    val schedules = mutableListOf<AlarmScheduleRequest>()
    val cancels = mutableListOf<String>()

    override fun exactAlarmCapability(): ExactAlarmCapability =
        ExactAlarmCapability(canScheduleExactAlarms = canExact, sdkInt = 34)

    override fun schedule(request: AlarmScheduleRequest): AlarmScheduleResult =
        AlarmScheduleResult(mode = AlarmTriggerMode.AlarmClock, triggerAtUtcMillis = request.triggerAtUtcMillis)
            .also { schedules += request }

    override fun cancel(occurrenceId: String, memoId: String, reminderId: String) {
        cancels += occurrenceId
    }
}

private class AlarmGateway(private val canExact: Boolean) : AlarmPlatformGateway {
    val allowWhileIdleCalls = mutableListOf<Long>()

    override fun canScheduleExactAlarms(): Boolean = canExact

    override fun pendingIntent(occurrenceId: String, memoId: String, reminderId: String): PendingIntent = mockk()

    override fun setAlarmClock(triggerAtUtcMillis: Long, operation: PendingIntent) = Unit

    override fun setAndAllowWhileIdle(triggerAtUtcMillis: Long, operation: PendingIntent) {
        allowWhileIdleCalls += triggerAtUtcMillis
    }

    override fun setInexact(triggerAtUtcMillis: Long, operation: PendingIntent) = Unit

    override fun cancel(operation: PendingIntent) = Unit
}

class ReminderExecutionContractTest : DataFunSpec() {
    init {
        test("identical plan re-applied must be a no-op — no repeated schedule binder calls") {
            val dir = createTempDirectory().toFile()
            val port = RecordingAlarmPort(canExact = true)
            val scheduler =
                ReminderRollingWindowScheduler(
                    port,
                    ReminderExecutionLedger(dir, DispatcherProvider(Dispatchers.Unconfined)),
                )
            val plan =
                listOf(
                    PlannedReminderAlarm("gen␟r1␟1000", "m1", "r1", 1_000L),
                    PlannedReminderAlarm("gen␟r2␟2000", "m2", "r2", 2_000L),
                )
            scheduler.applyPlan(plan)
            port.schedules.clear()
            port.cancels.clear()

            scheduler.applyPlan(plan)

            withClue("unchanged occurrences must not be rescheduled or cancelled") {
                port.cancels.shouldBeEmpty()
                port.schedules.shouldBeEmpty()
            }
        }

        test("setAndAllowWhileIdle result must not be reported as an exact trigger mode") {
            val gateway = AlarmGateway(canExact = false)
            val port = AndroidAlarmSchedulePort(gateway = gateway, sdkInt = 34)
            val result =
                port.schedule(
                    AlarmScheduleRequest(
                        occurrenceId = "gen␟r1␟1000",
                        triggerAtUtcMillis = 1_000L,
                        memoId = "m1",
                        reminderId = "r1",
                    ),
                )
            gateway.allowWhileIdleCalls shouldBe listOf(1_000L)
            withClue("setAndAllowWhileIdle is an inexact doze API and must not wear Exact*") {
                result.mode shouldBe AlarmTriggerMode.AllowWhileIdle
            }
        }
    }
}
