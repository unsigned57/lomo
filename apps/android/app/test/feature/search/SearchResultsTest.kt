package com.lomo.app.feature.search

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.MemoCollectionFixture
import com.lomo.app.testing.SearchDriver
import com.lomo.app.testing.fakes.FakeMemoSearchRepository
import com.lomo.domain.model.ProjectionFreshness
import com.lomo.domain.model.StorageLocation
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SearchResultsTest : AppFunSpec() {
    private val dispatcher = StandardTestDispatcher()
    private val fixture = MemoCollectionFixture()
    private val results = FakeMemoSearchRepository()

    init {
        extension(MainDispatcherExtension(dispatcher))

        test("clearing a search immediately hides loaded results and blank input never reads the journal") {
            runTest {
                results.matches("苏", "苏格拉底", "苏州")
                val search = openSearch()
                search.enter("   ")
                results.reads shouldBe 0
                search.rows() shouldBe emptyList()
                search.enter("苏")
                search.rows() shouldBe listOf("苏格拉底", "苏州")
                search.type("")
                runCurrent()
                search.rows() shouldBe emptyList()
                search.loading shouldBe false
            }
        }

        test("the latest query stays in progress until its results arrive") {
            runTest {
                val release = CompletableDeferred<Unit>()
                results.matches("n", "old")
                results.matches("notes", "latest")
                results.beforeLoad = { release.await() }
                val search = openSearch()
                search.type("n")
                runCurrent()
                search.enter("notes")
                search.loading shouldBe true
                search.rows() shouldBe emptyList()
                release.complete(Unit)
                search.settle()
                search.loading shouldBe false
                search.rows() shouldBe listOf("latest")
            }
        }

        test("undoing a keystroke before the next search keeps the completed results idle") {
            runTest {
                results.matches("notes", "first note")
                val search = openSearch()
                search.enter("notes")
                search.type("notesx")
                runCurrent()
                search.enter("notes")

                search.rows() shouldBe listOf("first note")
                search.loading shouldBe false
            }
        }

        test("clearing and reentering a query waits for the newly stored results") {
            runTest {
                results.matches("notes", "before")
                val search = openSearch()
                search.enter("notes")
                search.enter("")
                results.matches("notes", "after")
                val release = CompletableDeferred<Unit>()
                results.beforeLoad = { release.await() }
                search.enter("notes")
                search.loading shouldBe true
                search.rows() shouldBe emptyList()
                release.complete(Unit)
                runCurrent()
                search.rows() shouldBe listOf("after")
                search.loading shouldBe false
            }
        }

        test("a late response to an older search cannot replace the current results") {
            runTest {
                val slow = CompletableDeferred<Unit>()
                results.beforeLoad = { if (it == "old") slow.await() }
                results.matches("old", "obsolete")
                results.matches("new", "current")
                val search = openSearch()
                search.enter("old")
                search.loading shouldBe true
                search.enter("new")
                search.rows() shouldBe listOf("current")
                slow.complete(Unit)
                runCurrent()
                search.rows() shouldBe listOf("current")
                search.loading shouldBe false
            }
        }

        test("scrolling reveals all results in their original order, once each, across uneven pages") {
            runTest {
                val rows = List(73) { "hit $it" }
                results.pagedMatches("hit", rows.take(31), rows.subList(31, 58), rows.drop(58))
                val search = openSearch()
                search.enter("hit")
                search.scrollThroughResults() shouldBe rows
            }
        }

        test("the same open search follows workspace permission loss, recovery and a change of library") {
            runTest {
                fixture.engine.clearWorkspace()
                val search = openSearch()
                search.enter("notes")
                results.reads shouldBe 0
                results.matches("notes", "first library")
                fixture.engine.activateWorkspace(StorageLocation("/first"), null)
                search.settle()
                search.rows() shouldBe listOf("first library")
                val permittedReads = results.reads
                fixture.engine.publishProjectionFreshness(ProjectionFreshness.Unavailable)
                runCurrent()
                search.rows() shouldBe emptyList()
                results.reads shouldBe permittedReads
                val revision = checkNotNull(fixture.engine.workspaceAuthority.value).projectionRevision
                fixture.engine.publishProjectionFreshness(ProjectionFreshness.Verified(revision + 1uL))
                search.settle()
                search.rows() shouldBe emptyList()
                results.reads shouldBe permittedReads
                fixture.engine.publishProjectionFreshness(ProjectionFreshness.Verified(revision))
                search.settle()
                search.rows() shouldBe listOf("first library")
                fixture.engine.clearWorkspace()
                runCurrent()
                search.rows() shouldBe emptyList()
                results.matches("notes", "second library")
                fixture.engine.activateWorkspace(StorageLocation("/second"), null)
                search.settle()
                search.rows() shouldBe listOf("second library")
            }
        }

        test("an invalid query gets an error and a later search can succeed") {
            runTest {
                results.reject("bad", IllegalArgumentException("malformed page MATCH"))
                results.matches("good", "recovered")
                val search = openSearch()
                search.enter("bad")
                search.error shouldBe "Failed to search memos: malformed page MATCH"
                search.loading shouldBe false
                search.dismissError()
                search.enter("good")
                search.error shouldBe null
                search.rows() shouldBe listOf("recovered")
            }
        }
    }

    private fun TestScope.openSearch() = SearchDriver(this, dispatcher, fixture, results)
}
