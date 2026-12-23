package com.lomo.app.testing.fakes

import com.lomo.domain.model.ReminderInterval
import com.lomo.domain.repository.ReminderCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class FakeReminderCoordinator : ReminderCoordinator {
    override val globalInterval: StateFlow<ReminderInterval> = MutableStateFlow(ReminderInterval.ONE_MINUTE)

    val completed = mutableSetOf<Pair<String, String>>()
    var markDoneFailure: Throwable? = null

    override suspend fun setGlobalInterval(interval: ReminderInterval) = Unit

    override suspend fun syncForMemo(memoId: String) = Unit

    override suspend fun cancelForMemo(memoId: String, reminderIds: Set<String>) = Unit

    override suspend fun rebuildAll() = Unit

    override suspend fun snooze(memoId: String, reminderId: String) = Unit

    override suspend fun markDone(memoId: String, reminderId: String) {
        markDoneFailure?.let { throw it }
        completed += memoId to reminderId
    }

    override suspend fun recordFired(memoId: String, reminderId: String) = Unit
}
