package com.lomo.data.repository

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.lomo.data.engine.store.StoreCommit
import com.lomo.data.engine.store.StoreInvalidationScope
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first

private class ProjectionPagingSource : PagingSource<Int, String>() {
    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, String> =
        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)

    override fun getRefreshKey(state: PagingState<Int, String>): Int? = null
}

private fun commit(
    revision: Long,
    sequence: Long,
    scopes: List<StoreInvalidationScope>,
    idempotentReplay: Boolean = false,
): StoreCommit = StoreCommit(
    coreRevision = revision,
    eventSequence = sequence,
    scopes = scopes,
    idempotentReplay = idempotentReplay,
)

class StoreInvalidationBusTest :
    FunSpec({
        test("every accepted commit invalidates every paging consumer") {
            val bus = StoreInvalidationBus()
            val memoList = ProjectionPagingSource()
            val trash = ProjectionPagingSource()
            bus.register(memoList)
            bus.register(trash)

            bus.publish(
                commit(
                    revision = 1,
                    sequence = 1,
                    scopes = listOf(StoreInvalidationScope.MemoList, StoreInvalidationScope.Stats),
                ),
            )

            memoList.invalid shouldBe true
            trash.invalid shouldBe true
            bus.publications.value.coreRevision shouldBe 1
            bus.publications.value.eventSequence shouldBe 1
            bus.publications.value.scopes shouldContainExactly
                setOf(StoreInvalidationScope.MemoList, StoreInvalidationScope.Stats)
        }

        test("idempotent replay and older commit do not regress or repeat publication") {
            val bus = StoreInvalidationBus()
            bus.publish(
                commit(
                    revision = 2,
                    sequence = 2,
                    scopes = listOf(StoreInvalidationScope.MemoList),
                ),
            )
            val afterCommit = ProjectionPagingSource()
            bus.register(afterCommit)

            bus.publish(
                commit(
                    revision = 2,
                    sequence = 2,
                    scopes = emptyList(),
                    idempotentReplay = true,
                ),
            )
            bus.publish(
                commit(
                    revision = 1,
                    sequence = 1,
                    scopes = listOf(StoreInvalidationScope.MemoList),
                ),
            )

            afterCommit.invalid shouldBe false
            bus.publications.value.coreRevision shouldBe 2
            bus.publications.value.eventSequence shouldBe 2
        }

        test("publicationsFor emits immediately even after a disjoint scoped commit") {
            val bus = StoreInvalidationBus()
            bus.publish(commit(1, 1, listOf(StoreInvalidationScope.Pin)))

            val initial = bus.publicationsFor(setOf(StoreInvalidationScope.Stats)).first()
            initial.coreRevision shouldBe 1
            initial.scopes shouldContainExactly setOf(StoreInvalidationScope.Pin)
        }

        test("event gap promotes scoped commit to full invalidation") {
            val bus = StoreInvalidationBus()
            bus.publish(commit(1, 1, listOf(StoreInvalidationScope.Stats)))
            val memoList = ProjectionPagingSource()
            bus.register(memoList)

            bus.publish(commit(3, 3, listOf(StoreInvalidationScope.Stats)))

            memoList.invalid shouldBe true
            bus.publications.value.scopes shouldContainExactly setOf(StoreInvalidationScope.Full)
        }

        test("higher rebuild revision full-invalidates once and stale rebuild is ignored") {
            val bus = StoreInvalidationBus()
            bus.publish(commit(1, 1, listOf(StoreInvalidationScope.MemoList)))
            val beforeRebuild = ProjectionPagingSource()
            bus.register(beforeRebuild)
            bus.publishRebuild(highWaterRevision = 4)
            val afterRebuild = ProjectionPagingSource()
            bus.register(afterRebuild)
            bus.publishRebuild(highWaterRevision = 3)

            beforeRebuild.invalid shouldBe true
            afterRebuild.invalid shouldBe false
            bus.publications.value.coreRevision shouldBe 4
            bus.publications.value.eventSequence shouldBe null
            bus.publications.value.scopes shouldContainExactly setOf(StoreInvalidationScope.Full)
        }

        test("publishing a durable commit advances the clock and invalidates accepted-row paging") {
            val bus = StoreInvalidationBus()
            val pending = ProjectionPagingSource()
            bus.register(pending)
            bus.publish(
                commit(
                    revision = 1,
                    sequence = 1,
                    scopes = listOf(StoreInvalidationScope.MemoList),
                ),
            )
            val afterPending = ProjectionPagingSource()
            bus.register(afterPending)

            bus.publish(
                commit(
                    revision = 2,
                    sequence = 2,
                    scopes = listOf(StoreInvalidationScope.MemoList, StoreInvalidationScope.Stats),
                ),
            )

            pending.invalid shouldBe true
            afterPending.invalid shouldBe true
            bus.publications.value.coreRevision shouldBe 2
            bus.publications.value.eventSequence shouldBe 2
        }

        test("publicationsFor emits immediately even after a disjoint scoped commit") {
            val bus = StoreInvalidationBus()
            bus.publish(commit(1, 1, listOf(StoreInvalidationScope.Pin)))

            val initial = bus.publicationsFor(setOf(StoreInvalidationScope.Stats)).first()
            initial.coreRevision shouldBe 1
            initial.scopes shouldContainExactly setOf(StoreInvalidationScope.Pin)
        }

        test("archive projection replacement re-anchors to a lower high-water and accepts the next commit") {
            val bus = StoreInvalidationBus()
            bus.publish(commit(9, 9, listOf(StoreInvalidationScope.MemoList)))
            val beforeReplace = ProjectionPagingSource()
            bus.register(beforeReplace)

            bus.reanchorProjection(highWaterRevision = 2)
            val afterReplace = ProjectionPagingSource()
            bus.register(afterReplace)
            bus.publish(commit(3, 3, listOf(StoreInvalidationScope.MemoList)))

            beforeReplace.invalid shouldBe true
            afterReplace.invalid shouldBe true
            bus.publications.value.coreRevision shouldBe 3
            bus.publications.value.eventSequence shouldBe 3
        }

        test("a receipt violating the publication protocol surfaces a structured ProtocolFailure") {
            val bus = StoreInvalidationBus()
            val memoList = ProjectionPagingSource()
            bus.register(memoList)

            val failure =
                shouldThrow<com.lomo.domain.model.EngineCommandFailureException> {
                    bus.publish(commit(revision = 0, sequence = 0, scopes = emptyList()))
                }

            failure.failure.code shouldBe StoreInvalidationBus.PROTOCOL_FAILURE_CODE
            memoList.invalid shouldBe false
        }

        test("reanchor to a lower-water generation accepts the new store's next commit") {
            val bus = StoreInvalidationBus()
            bus.publish(commit(10, 10, listOf(StoreInvalidationScope.MemoList)))
            val beforeSwitch = ProjectionPagingSource()
            bus.register(beforeSwitch)

            bus.reanchor(generation = 2, highWaterRevision = 3)
            val afterSwitch = ProjectionPagingSource()
            bus.register(afterSwitch)
            bus.publish(commit(4, 4, listOf(StoreInvalidationScope.MemoList)))

            beforeSwitch.invalid shouldBe true
            afterSwitch.invalid shouldBe true
            bus.publications.value.coreRevision shouldBe 4
            bus.publications.value.eventSequence shouldBe 4
        }

        test("sequence without revision or sequence regression full-invalidates instead of crashing") {
            val bus = StoreInvalidationBus()
            bus.publish(commit(1, 1, listOf(StoreInvalidationScope.MemoList)))
            val afterContradiction = ProjectionPagingSource()
            bus.register(afterContradiction)

            bus.publish(commit(1, 2, listOf(StoreInvalidationScope.MemoList)))

            afterContradiction.invalid shouldBe true
            bus.publications.value.coreRevision shouldBe 1
            bus.publications.value.eventSequence shouldBe 2
            bus.publications.value.scopes shouldContainExactly setOf(StoreInvalidationScope.Full)

            val afterRegression = ProjectionPagingSource()
            bus.register(afterRegression)
            bus.publish(commit(3, 2, listOf(StoreInvalidationScope.Stats)))

            afterRegression.invalid shouldBe true
            bus.publications.value.coreRevision shouldBe 3
            bus.publications.value.eventSequence shouldBe 2
            bus.publications.value.scopes shouldContainExactly setOf(StoreInvalidationScope.Full)
        }
    })
