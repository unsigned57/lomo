package com.lomo.data.repository

import app.cash.turbine.test
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.DailyReviewOptions
import com.lomo.domain.model.DailyReviewSort
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.EditableMemoSnapshot
import com.lomo.domain.model.EngineCommandFailureException
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoContentKind
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.MemoRevisionCursor
import com.lomo.domain.model.MemoSortOption
import com.lomo.domain.model.MemoUpdateAttempt
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoStatisticsRepository
import com.lomo.domain.repository.MemoTaskRepository
import com.lomo.domain.repository.MemoTrashRepository
import com.lomo.domain.repository.MemoVersionRepository
import com.lomo.domain.repository.WorkspaceStateResolver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class WorkspaceQueriesTest : DataFunSpec() {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 7, 3)

    private fun at(day: Int, hour: Int = 8, minute: Int = 15) =
        today.withDayOfMonth(day).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    init {
        test("recent notes have bounded previews and selecting one loads its complete text") {
            workspaceTest { notes ->
                openLibrary(notes)
                saveNote("older", at(1))
                val body = "a long note ".repeat(300) + "end"
                val latest = saveNote(body, at(2))
                val reader = get<MemoQueryRepository>()
                reader.getMemoCount() shouldBe 2
                val preview = reader.getRecentMemos(1).single()
                preview.id shouldBe latest.id
                preview.contentKind shouldBe MemoContentKind.Preview
                (preview.content.isNotBlank() && preview.content.length < body.length) shouldBe true
                reader.getMemoById(preview.id)?.content shouldBe body
                reader.rankInMainListQuery(MemoQuerySpec.fromFilter(), latest.id) shouldBe 0
                reader.rankInMainListQuery(MemoQuerySpec.fromFilter(), "absent") shouldBe null
            }
        }

        test("both ends of a date range are inclusive and editing changes the updated order") {
            workspaceTest { notes ->
                openLibrary(notes)
                saveNote("outside before", at(1, 23, 59))
                val morning = saveNote("start", at(2, 0, 0))
                val evening = saveNote("end", at(3, 23, 59))
                saveNote("outside after", at(4, 0, 0))
                val reader = get<MemoQueryRepository>()
                val spec = MemoQuerySpec.fromFilter(
                    filter = MemoListFilter(
                        startDate = today.minusDays(1),
                        endDate = today,
                        sortOption = MemoSortOption.UPDATED_TIME,
                        sortAscending = true,
                    ),
                )
                suspend fun visible() = reader.getMainListPagingSource(spec).loadPage(20).map(Memo::id)
                visible() shouldBe listOf(morning.id, evening.id)
                get<MemoMutationRepository>().updateMemo(edit(morning, "changed"))
                visible() shouldBe listOf(evening.id, morning.id)
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                visible() shouldBe listOf(evening.id, morning.id)
                get<WorkspaceStateResolver>().refreshMemos()
                visible() shouldBe listOf(evening.id, morning.id)
            }
        }

        test("filtered daily review pages contain every matching note exactly once") {
            workspaceTest { notes ->
                openLibrary(notes)
                val first = saveNote("- [ ] one", today.minusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli())
                saveNote("unrelated", at(2))
                val last = saveNote("- [ ] three", at(3))
                val reader = get<MemoQueryRepository>()
                val options = DailyReviewOptions(DailyReviewSort.PAST, MemoListFilter(hasTodo = true))
                val page = reader.getDailyReviewPage(options, seed = 71L, cursor = null, limit = 1)
                val remaining = reader.getDailyReviewPage(
                    options,
                    seed = 71L,
                    cursor = checkNotNull(page.nextCursor),
                    limit = 1,
                )
                page.ids + remaining.ids shouldBe listOf(first.id, last.id)
                remaining.nextCursor shouldBe null
            }
        }

        test("versions link to their original body and a restore keeps the note identity") {
            workspaceTest { notes ->
                openLibrary(notes)
                val initial = saveNote("first version")
                val editor = get<MemoMutationRepository>()
                editor.updateMemo(edit(initial, "second version"))
                val reader = get<MemoQueryRepository>()
                val changed = checkNotNull(reader.getMemoById(initial.id))
                val history = get<MemoVersionRepository>()
                val newest = history.listMemoRevisions(changed, cursor = null, limit = 1)
                val earlier = history.listMemoRevisions(changed, checkNotNull(newest.nextCursor), 1)
                val current = newest.items.single()
                val original = earlier.items.single()
                current.memoContent shouldBe "second version"
                current.isCurrent shouldBe true
                (current.revisionId == original.revisionId) shouldBe false
                original.memoContent shouldBe "first version"
                original.isCurrent shouldBe false
                shouldThrow<EngineCommandFailureException> {
                    history.listMemoRevisions(changed, MemoRevisionCursor("not-a-continuation"), 1)
                }
                editor.restoreMemoRevision(changed, original, MemoOperationId.mint())
                reader.getMemoById(initial.id)?.content shouldBe "first version"
            }
        }

        test("statistics subscribers see a save without having to reopen the screen") {
            workspaceTest { notes ->
                openLibrary(notes)
                val reports = get<MemoStatisticsRepository>()
                reports.observeMemoStatistics(zone, today).map { it.totalMemos }.distinctUntilChanged().test {
                    awaitItem() shouldBe 0
                    saveNote("new", at(1))
                    awaitItem() shouldBe 1
                    cancelAndIgnoreRemainingEvents()
                }
            }
        }

        test("sidebar and statistics agree, and a new library has none of the previous counts") {
            workspaceTest { root ->
                openLibrary(root.resolve("work"))
                saveNote("meeting #work #life", at(1))
                saveNote("planning #work", at(2, minute = 30))
                val reports = get<MemoStatisticsRepository>()
                val sidebar = reports.getSidebarStatisticsFlow().first()
                sidebar.memoCount shouldBe 2
                sidebar.tagCounts.associate { it.name to it.count } shouldBe mapOf("work" to 2, "life" to 1)
                sidebar.memoCountByDate.size shouldBe 2
                val stats = reports.getMemoStatistics(zone, today)
                stats.totalMemos shouldBe 2
                stats.hourlyDistribution shouldBe mapOf(8 to 2)
                stats.earliestDailyMemoTime shouldBe LocalTime.of(8, 15)
                stats.tagCounts.associate { it.name to it.count } shouldBe mapOf("work" to 2, "life" to 1)
                get<EngineReadinessRepository>().clearWorkspace()
                reports.getSidebarStatisticsFlow().first().memoCount shouldBe 0
                openLibrary(root.resolve("personal"))
                reports.getSidebarStatisticsFlow().first().memoCountByDate.size shouldBe 0
                reports.getMemoStatistics(zone, today).totalMemos shouldBe 0
            }
        }

        test("a task edit survives trash, restore and reopening the workspace") {
            workspaceTest { notes ->
                openLibrary(notes)
                val note = saveNote("- [ ] unfinished")
                val tasks = get<MemoTaskRepository>()
                tasks.toggleTask(tasks.listTasks().single(), done = true)
                tasks.listTasks().single().done shouldBe true
                val reader = get<MemoQueryRepository>()
                val edited = checkNotNull(reader.getMemoById(note.id))
                get<MemoMutationRepository>().deleteMemo(edited, MemoOperationId.mint())
                tasks.listTasks() shouldBe emptyList()
                reader.getMemoCount() shouldBe 0
                val trash = get<MemoTrashRepository>()
                val deleted = trash.getDeletedMemosPagingSource().loadPage(5).single()
                deleted.id shouldBe note.id
                trash.restoreMemo(deleted, MemoOperationId.mint())
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(notes)
                tasks.listTasks().single().done shouldBe true
                reader.getMemoById(note.id)?.content shouldBe edited.content
            }
        }
    }
}

private fun edit(memo: Memo, content: String) = MemoUpdateAttempt(
    MemoOperationId.mint(),
    DraftId.mint(),
    EditableMemoSnapshot.fromFullSnapshot(memo),
    content,
)
