package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.fakes.testMemoUiMapper
import com.lomo.domain.model.Memo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest

/*
 * Behavior Contract:
 * - Unit under test: MemoUiMapper cached-model governance.
 * - Owning layer: app.
 * - Priority tier: P1.
 * - Capability: the shared UI-model cache keeps rows until LRU capacity forces eviction; mapping
 *   one screen's collection must not evict rows that another screen's list still renders.
 *
 * Scenarios:
 * - Given rows cached by one list, when another screen maps a disjoint list, then the first
 *   list's rows still hit the cache instead of being dropped by a cross-screen purge.
 * - Given more distinct memos than the cache bound, when they are all mapped, then the cache
 *   stays bounded and the oldest entries are evicted.
 *
 * Observable outcomes:
 * - peekCachedUiModel hit/miss outcomes after cross-screen mapping and after over-capacity mapping,
 *   plus cacheStats hit/miss/eviction/size counters.
 *
 * TDD proof:
 * - RED for cross-screen retention: mapToUiModels purged every cached id absent from the current
 *   list, so a disjoint list wiped the first list's rows and the peek returned null.
 *
 * Excludes:
 * - Paging transforms, Compose rendering, and dispatcher lanes (covered by ViewModel suites).
 *
 * Test Change Justification:
 * Reason category: Mechanical formatting and import alignment for MemoUiMapperCacheGovernance.
 * Old behavior/assertion being replaced: None; existing scenario bodies and expected results are retained.
 * Why old assertion is no longer correct: Existing assertions remain correct. Layout, imports, and equivalent
 * fixture declaration syntax do not change their behavior.
 * Coverage preserved by: The existing scenarios, including given rows cached by one list when a disjoint list
 * maps then the first rows still hit; given more memos than the cache bound when all are mapped then the
 * oldest entries are evicted.
 * Why this is not fitting the test to the implementation: No expected result is relaxed or replaced; the
 * original behavior locks remain executable.
 */
class MemoUiMapperCacheGovernanceTest : AppFunSpec() {
    init {
        test("given rows cached by one list when a disjoint list maps then the first rows still hit") {
            runTest {
                val mapper = testMemoUiMapper()
                val listA = listOf(memo("a-1"), memo("a-2"))
                val listB = listOf(memo("b-1"), memo("b-2"), memo("b-3"))

                mapper.mapToUiModels(listA, null, null, MediaLocations())
                mapper.mapToUiModels(listB, null, null, MediaLocations())

                // Another screen's list must not evict rows the first list still renders.
                mapper.peekCachedUiModel(listA[0], null, null, MediaLocations(), listA[0].reminders) shouldNotBe null
                mapper.peekCachedUiModel(listA[1], null, null, MediaLocations(), listA[1].reminders) shouldNotBe null
                mapper.peekCachedUiModel(listB[0], null, null, MediaLocations(), listB[0].reminders) shouldNotBe null

                val stats = mapper.cacheStats()
                stats.evictions shouldBe 0L
                stats.size shouldBe 5
                stats.hits shouldBe 3L
            }
        }

        test("given more memos than the cache bound when all are mapped then the oldest entries are evicted") {
            runTest {
                val mapper = testMemoUiMapper()
                val memos = List(556) { index -> memo("m-$index") }

                mapper.mapToUiModels(memos, null, null, MediaLocations())

                // The 512-entry cache retains the newest rows across a full paging window.
                mapper.peekCachedUiModel(memos[0], null, null, MediaLocations(), memos[0].reminders) shouldBe null
                mapper.peekCachedUiModel(memos[43], null, null, MediaLocations(), memos[43].reminders) shouldBe null
                mapper.peekCachedUiModel(memos[44], null, null, MediaLocations(), memos[44].reminders) shouldNotBe null
                mapper.peekCachedUiModel(
                    memos.last(),
                    null,
                    null,
                    MediaLocations(),
                    memos.last().reminders,
                ) shouldNotBe null

                val stats = mapper.cacheStats()
                stats.size shouldBe 512
                stats.evictions shouldBe 44L
                stats.hits shouldBe 2L
                stats.misses shouldBe 558L
            }
        }
    }

    private fun memo(id: String): Memo = Memo(
        id = id,
        timestamp = 1L,
        content = "content-$id",
        rawContent = "content-$id",
        dateKey = "2026_04_02",
    )
}
