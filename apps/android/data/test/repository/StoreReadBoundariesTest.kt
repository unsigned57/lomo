package com.lomo.data.repository

import androidx.paging.PagingSource
import com.lomo.data.engine.store.StoreMemoPage
import com.lomo.data.engine.store.StoreMemoSnapshot
import com.lomo.data.engine.store.StoreMemoSummary
import com.lomo.data.engine.store.StoreReadPort
import com.lomo.data.engine.store.StoreSidebarDateCount
import com.lomo.data.engine.store.StoreSidebarProjection
import com.lomo.data.engine.store.StoreSidebarTagCount
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.fakes.FakeEngineReadinessRepository
import com.lomo.domain.model.EngineCommandFailure
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.EngineFailureCategory
import com.lomo.domain.model.EngineReadiness
import com.lomo.domain.model.EngineRetryDisposition
import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.MemoTagCount
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

/** Native failures and extreme counts that would require a corrupt or enormous workspace to reproduce. */
class StoreReadBoundariesTest : DataFunSpec() {
    init {
        test("a stale gallery page reloads, ordinary failures surface, and cancellation propagates") {
            val port = mockk<StoreReadPort>()
            val library = reader(port)
            val gallery = library.getGalleryItemsPagingSource()
            every { port.queryGalleryPage(any(), any(), any(), any()) } throws EngineCommandFailureException(
                EngineCommandFailure(
                    category = EngineFailureCategory.CONFLICT,
                    code = "stale_cursor",
                    retryDisposition = EngineRetryDisposition.TRANSIENT,
                    operationId = null,
                    jobId = null,
                    diagnostic = "revision advanced",
                ),
            )
            gallery.load(PagingSource.LoadParams.Append("old", 20, false))
                .shouldBeInstanceOf<PagingSource.LoadResult.Invalid<String, GalleryMemo>>()

            val notes = library.getMainListPagingSource(MemoQuerySpec.fromFilter())
            val first = PagingSource.LoadParams.Refresh<String>(null, 20, false)
            val offline = IOException("media unavailable")
            every { port.queryGalleryPage(any(), any(), any(), any()) } throws offline
            every { port.queryMemos(any(), any(), any(), any(), any()) } throws offline
            gallery.load(first).shouldBeInstanceOf<PagingSource.LoadResult.Error<String, GalleryMemo>>()
                .throwable shouldBe offline
            notes.load(first).shouldBeInstanceOf<PagingSource.LoadResult.Error<String, Memo>>()
                .throwable shouldBe offline
            every { port.queryGalleryPage(any(), any(), any(), any()) } throws CancellationException("cancelled")
            every { port.queryMemos(any(), any(), any(), any(), any()) } throws CancellationException("cancelled")
            shouldThrow<CancellationException> { gallery.load(first) }
            shouldThrow<CancellationException> { notes.load(first) }
        }

        test("locating a deep note never needs the preceding rows and a missing identity has no rank") {
            val port = mockk<StoreReadPort>()
            every { port.queryMemos(any(), any(), any(), any(), any()) } answers {
                check(thirdArg<Int>() <= 30) { "rank lookup requested a full listing" }
                if (arg<String?>(3) == "deep") memoRows("deep", before = 95_007) else memoRows("head")
            }
            val library = reader(port)
            library.rankInMainListQuery(MemoQuerySpec.fromFilter(), "deep") shouldBe 95_007
            library.rankInMainListQuery(MemoQuerySpec.fromFilter(), "missing") shouldBe null
        }

        test("an oversized total cannot wrap into a negative count") {
            val port = mockk<StoreReadPort>()
            every { port.queryCount(any()) } returns Int.MAX_VALUE.toLong() + 1L
            shouldThrow<IllegalArgumentException> { reader(port).getMemoCount() }
        }

        test("unavailable libraries disclose no counts and do not query native storage") {
            runTest {
                val port = mockk<StoreReadPort>()
                val unavailable = FakeEngineReadinessRepository(EngineReadiness.AwaitingWorkspaceSelection)
                val stats = StoreMemoStatisticsRepository(
                    port,
                    mockk(),
                    StoreInvalidationBus(),
                    unavailable,
                    backgroundScope,
                )
                StoreMemoQueryRepository(port, StoreInvalidationBus(), unavailable).getMemoCount() shouldBe 0
                val summary = stats.getSidebarStatisticsFlow().first()
                summary.memoCount shouldBe 0
                summary.tagCounts shouldBe emptyList()
                summary.memoCountByDate shouldBe emptyMap()
                stats.getSidebarStatisticsFlow().first().memoCountByDate.size shouldBe 0
                stats.getMemoStatistics(ZoneId.of("UTC"), LocalDate.of(2026, 6, 1)).totalMemos shouldBe 0
            }
        }

        test("sidebar and active days share a single aggregate read without loading any notes") {
            runTest {
                val port = mockk<StoreReadPort>()
                val summary = StoreSidebarProjection(
                    schemaVersion = 1u,
                    memoCount = 100_000,
                    dateCounts = listOf(StoreSidebarDateCount("2026-03-16", 100_000)),
                    tagCounts = listOf(StoreSidebarTagCount("all", 100_000)),
                )
                every { port.sidebarProjection() } returns summary andThenThrows IOException("read budget exhausted")
                val reports = StoreMemoStatisticsRepository(
                    port,
                    mockk(),
                    StoreInvalidationBus(),
                    FakeEngineReadinessRepository(),
                    backgroundScope,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )
                val days = async { reports.getSidebarStatisticsFlow().first().memoCountByDate.size }
                val sidebar = async { reports.getSidebarStatisticsFlow().first() }
                days.await() shouldBe 1
                sidebar.await().memoCount shouldBe 100_000
                sidebar.await().tagCounts shouldBe listOf(MemoTagCount("all", 100_000))
            }
        }

        test("a preview shows the filename's original date spelling and includes its own character count") {
            val port = mockk<StoreReadPort>()
            val page = memoRows("a", "b", "c")
            val paths = listOf("2026_11_24.md", "memos/11-24-2026.md", "2026_11_24.MD")
            every { port.queryMemos(any(), any(), any(), any(), any()) } returns page.copy(
                items = page.items.zip(paths) { row, path ->
                    row.copy(sourcePath = path, timePart = "09:30", charCount = 12_000L)
                },
            )
            val notes = reader(port).getRecentMemos(3)
            notes.map { it.displayTimestamp() } shouldBe listOf(
                "2026_11_24 09:30",
                "11-24-2026 09:30",
                "2026_11_24 09:30",
            )
            notes.map { it.projectedCharCount } shouldBe List(3) { 12_000L }
        }
    }

    private fun reader(port: StoreReadPort) =
        StoreMemoQueryRepository(port, StoreInvalidationBus(), FakeEngineReadinessRepository())
}

internal fun memoRows(vararg ids: String, before: Long = 0): StoreMemoPage = StoreMemoPage(
    items = ids.map { seededSnapshot(it, it).summary },
    nextCursor = null,
    highWaterRevision = 7,
    queryFingerprint = "opaque",
    itemsBefore = before,
)

internal fun seededSnapshot(
    id: String,
    body: String,
    reminders: List<com.lomo.domain.model.ReminderMarker> = emptyList(),
): StoreMemoSnapshot = StoreMemoSnapshot(
    summary = StoreMemoSummary(
        memoId = id,
        sourcePath = "memos/2026_07_21.md",
        fileFingerprint = "ff-$id",
        updatedAtMs = 1_001L,
        createdAtMs = 1_000L,
        hasTodo = false,
        hasUrl = false,
        hasAttachment = false,
        isPinned = false,
        isTrashed = false,
        bodyPreview = body,
        contentRevision = 1L,
        charCount = body.length.toLong(),
        reminders = reminders,
    ),
    body = body,
)

internal suspend fun PagingSource<String, Memo>.loadPage(loadSize: Int): List<Memo> =
    page(PagingSource.LoadParams.Refresh(null, loadSize, false)).data

internal suspend fun <T : Any> PagingSource<String, T>.page(
    request: PagingSource.LoadParams<String>,
): PagingSource.LoadResult.Page<String, T> = when (val result = load(request)) {
    is PagingSource.LoadResult.Page -> result
    is PagingSource.LoadResult.Error -> throw result.throwable
    is PagingSource.LoadResult.Invalid -> error("Unexpectedly invalid page")
}
