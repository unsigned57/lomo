package com.lomo.data.testing.fakes

import com.lomo.domain.model.ReminderInterval
import com.lomo.domain.repository.ReminderCoordinator
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class FakeReminderCoordinator : ReminderCoordinator {
    override val globalInterval: StateFlow<ReminderInterval> = MutableStateFlow(ReminderInterval.ONE_MINUTE)

    val syncForMemoCalls = mutableListOf<String>()
    val cancelForMemoCalls = mutableListOf<Pair<String, Set<String>>>()
    var rebuildAllCount = 0
        private set

    override suspend fun setGlobalInterval(interval: ReminderInterval) = Unit

    override suspend fun syncForMemo(memoId: String) {
        syncForMemoCalls += memoId
    }

    override suspend fun cancelForMemo(memoId: String, reminderIds: Set<String>) {
        currentCoroutineContext().ensureActive()
        cancelForMemoCalls += memoId to reminderIds
    }

    override suspend fun rebuildAll() {
        rebuildAllCount++
    }

    override suspend fun snooze(memoId: String, reminderId: String) = Unit

    override suspend fun markDone(memoId: String, reminderId: String) = Unit

    override suspend fun recordFired(memoId: String, reminderId: String) = Unit
}
