package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.repository.MemoQueryRepository
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class WorkspaceFiltersTest : DataFunSpec() {
    init {
        test("the list and the reveal position use the same date, attachment, URL and task rules") {
            workspaceTest { notes ->
                notes.resolve("2026_04_01.md").writeText("- 10:00\nplain text\n")
                notes.resolve("2026_04_02.md").writeText("- 10:00\n\n- [ ] task https://example.com\n")
                notes.resolve("2026_04_03.md").writeText("- 10:00\nphoto ![[image.png]]\n")
                notes.resolve("2026_04_04.md").writeText("- 10:00\n\n- [ ] photo https://example.com ![[image.png]]\n")
                openLibrary(notes)
                val reader = get<MemoQueryRepository>()
                val all = reader.getRecentMemos(10).associate { it.dateKey to it.id }
                suspend fun dates(filter: MemoListFilter): List<String> {
                    val query = MemoQuerySpec.fromFilter(filter = filter)
                    val result = reader.getMainListPagingSource(query).loadPage(10)
                    val first = result.first()
                    reader.rankInMainListQuery(query, first.id) shouldBe 0
                    return result.map { it.dateKey }
                }

                dates(MemoListFilter(hasTodo = true, hasAttachment = true, hasUrl = true)) shouldBe
                    listOf("2026_04_04")
                val withoutPhoto = MemoListFilter(hasTodo = true, hasAttachment = false, hasUrl = true)
                dates(withoutPhoto) shouldBe listOf("2026_04_02")
                reader.rankInMainListQuery(
                    MemoQuerySpec.fromFilter(filter = withoutPhoto),
                    all.getValue("2026_04_04"),
                ) shouldBe null
                dates(MemoListFilter(hasTodo = false, hasUrl = false, sortAscending = true)) shouldBe
                    listOf("2026_04_01", "2026_04_03")
                val reversed = MemoListFilter(startDate = LocalDate.of(2026, 4, 3), endDate = LocalDate.of(2026, 4, 2))
                dates(reversed) shouldBe listOf("2026_04_03", "2026_04_02")
            }
        }
    }
}
