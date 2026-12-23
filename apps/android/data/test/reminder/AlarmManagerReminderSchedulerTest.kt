package com.lomo.data.reminder

import com.lomo.data.engine.store.StorePort
import com.lomo.data.engine.store.StoreReminderPlan
import com.lomo.data.local.datastore.LomoReminderPreferencesStore
import com.lomo.data.repository.alwaysWritableWorkspaceMutationLease
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeEngineReadinessRepository
import com.lomo.domain.model.ReminderInterval
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AlarmManagerReminderSchedulerTest : DataFunSpec() {
    private class FakeReminderPreferencesStore(initial: ReminderInterval = ReminderInterval.DEFAULT) :
        LomoReminderPreferencesStore {
        val intervalFlow = MutableStateFlow(initial)
        val writes = mutableListOf<ReminderInterval>()

        override val reminderInterval: Flow<ReminderInterval>
            get() = intervalFlow

        override suspend fun updateReminderInterval(interval: ReminderInterval) {
            writes += interval
            intervalFlow.value = interval
        }
    }

    private fun scheduler(
        preferences: FakeReminderPreferencesStore,
        scope: CoroutineScope,
        storePort: StorePort = mockk(),
        readiness: EngineReadinessRepository = FakeEngineReadinessRepository(),
        rollingWindow: ReminderRollingWindowScheduler = mockk(),
    ): AlarmManagerReminderCoordinator = AlarmManagerReminderCoordinator(
        mutationLease = alwaysWritableWorkspaceMutationLease(),
        dispatcherProvider = DispatcherProvider.Default,
        storePort = storePort,
        readiness = readiness,
        reminderPreferences = preferences,
        appScope = scope,
        rollingWindow = rollingWindow,
    )

    init {
        test("given store-backed interval when observed then the state flow reflects the stored value") {
            runTest {
                val preferences = FakeReminderPreferencesStore(initial = ReminderInterval.THIRTY_MINUTES)
                val scheduler = scheduler(preferences, backgroundScope)
                runCurrent()

                scheduler.globalInterval.value shouldBe ReminderInterval.THIRTY_MINUTES
            }
        }

        test("given supported interval when written then the store persists it and flow updates") {
            runTest {
                val preferences = FakeReminderPreferencesStore()
                val scheduler = scheduler(preferences, backgroundScope)

                scheduler.setGlobalInterval(ReminderInterval.SIXTY_MINUTES)

                preferences.writes shouldContainExactly listOf(ReminderInterval.SIXTY_MINUTES)
                preferences.intervalFlow.value shouldBe ReminderInterval.SIXTY_MINUTES
            }
        }

        test("given stored interval when a reminder is snoozed then the durable binding uses that duration") {
            runTest {
                val preferences = FakeReminderPreferencesStore(initial = ReminderInterval.FIFTEEN_MINUTES)
                val durationSlot = slot<ReminderInterval>()
                val storePort =
                    mockk<StorePort> {
                        every { snoozeReminder(any(), capture(durationSlot)) } returns Unit
                        every { queryReminderPlan(any()) } returns
                            StoreReminderPlan(alarms = emptyList(), droppedCount = 0, workspaceGeneration = "g1")
                    }
                val readiness =
                    FakeEngineReadinessRepository().apply {
                        activateWorkspace(StorageLocation("ws"), mediaChange = null)
                    }
                val rollingWindow =
                    mockk<ReminderRollingWindowScheduler> {
                        coEvery { applyPlanForMemos(any(), any()) } returns
                            RollingWindowApplyResult(scheduled = emptyList(), cancelledCount = 0, unchangedCount = 0)
                    }
                val scheduler =
                    scheduler(
                        preferences,
                        scope = backgroundScope,
                        storePort = storePort,
                        readiness = readiness,
                        rollingWindow = rollingWindow,
                    )

                scheduler.snooze(memoId = "memo-1", reminderId = "rem-1")

                durationSlot.captured shouldBe ReminderInterval.FIFTEEN_MINUTES
                verify(exactly = 1) { storePort.snoozeReminder("rem-1", ReminderInterval.FIFTEEN_MINUTES) }
            }
        }
    }
}
