package com.lomo.app.testing.fakes

import com.lomo.domain.model.MemoTask
import com.lomo.domain.model.MemoTaskTarget
import com.lomo.domain.repository.MemoTaskRepository

internal class FakeTaskRepository(var tasks: List<MemoTask> = emptyList(), private val readBudget: Int? = null) :
    MemoTaskRepository {
    var onToggle: (MemoTaskTarget) -> Unit = { error("Unexpected change to task $it") }

    override suspend fun listTasks(limit: Int?): List<MemoTask> {
        if (readBudget != null) require(limit != null && limit <= readBudget) { "Task read exceeded its budget" }
        return if (limit == null) tasks else tasks.take(limit)
    }

    override suspend fun toggleTask(target: MemoTaskTarget) = onToggle(target)
}
