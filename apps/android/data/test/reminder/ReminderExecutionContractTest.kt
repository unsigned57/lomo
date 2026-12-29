package com.lomo.data.reminder

import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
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
    }
}
