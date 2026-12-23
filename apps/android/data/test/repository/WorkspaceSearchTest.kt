package com.lomo.data.repository

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.openLibrary
import com.lomo.data.testing.saveNote
import com.lomo.data.testing.workspaceTest
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.MemoQuerySpec
import com.lomo.domain.model.MemoSearchMode
import com.lomo.domain.model.MemoSortOption
import com.lomo.domain.model.TagPath
import com.lomo.domain.model.TagSelection
import com.lomo.domain.model.TagSelectionMode
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoMutationRepository
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoSearchRepository
import com.lomo.domain.usecase.MemoSearchUseCase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class WorkspaceSearchTest : DataFunSpec() {
    init {
        test("search only returns matching notes that satisfy the selected filters") {
            workspaceTest { root ->
                openLibrary(root)
                val note = saveNote("alpha is a note")
                saveNote("- [ ] beta task")
                val todo = saveNote("- [ ] alpha task")
                val search = get<MemoSearchRepository>()
                suspend fun results(filter: MemoListFilter) = search.searchPagingSource(
                    "alpha",
                    MemoSearchMode.Fulltext,
                    filter,
                ).loadPage(10).map { it.id }

                results(MemoListFilter(hasTodo = true)) shouldBe listOf(todo.id)
                results(MemoListFilter()) shouldContainExactlyInAnyOrder listOf(note.id, todo.id)
                search.warmupSearchIndex()
                results(MemoListFilter(hasTodo = true)) shouldBe listOf(todo.id)
            }
        }

        test("search trims whitespace, prefers pinned matches and never browses the journal on blank input") {
            workspaceTest { root ->
                openLibrary(root)
                val first = saveNote("- [ ] alpha one", 1_780_000_000_000L)
                val latest = saveNote("- [ ] alpha two", 1_780_000_100_000L)
                saveNote("alpha without a task")
                val queries = MemoSearchUseCase(get())
                val filter = MemoListFilter(hasTodo = true, sortOption = MemoSortOption.UPDATED_TIME)
                queries.getPagingSource("   ", filter).loadPage(10) shouldBe emptyList()
                get<MemoMutationRepository>().setMemoPinned(first.id, true, MemoOperationId.mint())
                queries.getPagingSource("  alpha ", filter).loadPage(10).map { it.id } shouldBe
                    listOf(first.id, latest.id)
            }
        }

        test("only fuzzy search matches pinyin initials and the result survives reopening the library") {
            workspaceTest { root ->
                openLibrary(root)
                val visit = saveNote("八达岭长城")
                saveNote("颐和园")
                val search = MemoSearchUseCase(get())
                suspend fun results(mode: MemoSearchMode) = search.getPagingSource(
                    " bdlcc ",
                    MemoListFilter(),
                    mode,
                ).loadPage(10).map { it.id }

                results(MemoSearchMode.Fulltext) shouldBe emptyList()
                results(MemoSearchMode.Fuzzy) shouldBe listOf(visit.id)
                get<EngineReadinessRepository>().clearWorkspace()
                openLibrary(root)
                results(MemoSearchMode.Fuzzy) shouldBe listOf(visit.id)
            }
        }

        test("text and reference browsing both page forward, go back and keep the visible note on refresh") {
            workspaceTest { root ->
                val entries = (1..55).map { "entry $it" }
                root.resolve("2026_07_10.md").writeText(
                    entries.mapIndexed { index, text -> "- 08:00:${index.toString().padStart(2, '0')}\n$text\n" }
                        .joinToString("\n"),
                )
                openLibrary(root)
                val searches = get<MemoSearchRepository>()
                for (text in listOf("", "entry")) {
                    fun results() = searches.searchPagingSource(text, MemoSearchMode.Fulltext, MemoListFilter())
                    val source = results()
                    val first = source.page(PagingSource.LoadParams.Refresh(null, 10, false))
                    val next = source.page(PagingSource.LoadParams.Append(checkNotNull(first.nextKey), 10, false))
                    val back = source.page(PagingSource.LoadParams.Prepend(checkNotNull(next.prevKey), 10, false))
                    back.data.map(Memo::id) shouldBe first.data.map(Memo::id)
                    val pages = mutableListOf(first, next)
                    while (pages.last().nextKey != null) {
                        check(pages.size <= entries.size) { "Paging returned a cycle" }
                        val cursor = checkNotNull(pages.last().nextKey)
                        pages += source.page(PagingSource.LoadParams.Append(cursor, 10, false))
                    }
                    val loaded = pages.flatMap { it.data }
                    loaded.map(Memo::content) shouldBe entries.asReversed()
                    val anchor = loaded.size / 2
                    val config = PagingConfig(pageSize = 10, initialLoadSize = 10, enablePlaceholders = false)
                    val key = source.getRefreshKey(PagingState(pages, anchor, config, 0))
                    val refreshed = results().page(PagingSource.LoadParams.Refresh(key, 10, false))
                    refreshed.data.map(Memo::id) shouldContain loaded[anchor].id
                }
            }
        }

        test("gallery pages and list anchors navigate the same notes without losing adjacent rows") {
            workspaceTest { root ->
                val links = (0..54).map { "images/photo-$it.png" }
                root.resolve("2026_07_10.md").writeText(
                    links.mapIndexed { index, url -> "- 08:00:${index.toString().padStart(2, '0')}\n![photo]($url)\n" }
                        .joinToString("\n"),
                )
                openLibrary(root, pictures = root)
                val reader = get<MemoQueryRepository>()
                val gallery = reader.getGalleryItemsPagingSource()
                val first = gallery.page(PagingSource.LoadParams.Refresh(null, 30, false))
                val next = gallery.page(PagingSource.LoadParams.Append(checkNotNull(first.nextKey), 30, false))
                val back = gallery.page(PagingSource.LoadParams.Prepend(checkNotNull(next.prevKey), 30, false))
                back.data shouldBe first.data
                val photos = first.data + next.data
                photos.map { it.imageUrls.single() } shouldBe links.asReversed()
                first.itemsBefore shouldBe PagingSource.LoadResult.Page.COUNT_UNDEFINED
                next.itemsAfter shouldBe PagingSource.LoadResult.Page.COUNT_UNDEFINED

                val selected = photos[40]
                val listing = reader.getMainListPagingSource(MemoQuerySpec.fromFilter())
                val page = listing.page(PagingSource.LoadParams.Refresh(null, 30, true))
                page.itemsAfter shouldBe links.size - page.data.size
                val state = PagingState(listOf(page), 2, PagingConfig(30), 0)
                reader.reanchorMainListToIdentity(selected.id)
                listing.invalid shouldBe true
                val anchor = listing.getRefreshKey(state)
                val returned = reader.getMainListPagingSource(MemoQuerySpec.fromFilter())
                    .page(PagingSource.LoadParams.Refresh(anchor, 30, true))
                returned.data.first().id shouldBe selected.id
                returned.itemsBefore shouldBe 40
            }
        }

        test("a superseded query cannot deliver rows and a blank continuation is rejected") {
            workspaceTest { root ->
                openLibrary(root)
                saveNote("obsolete")
                val searches = get<MemoSearchRepository>()
                val stale = searches.searchPagingSource("obsolete", MemoSearchMode.Fuzzy, MemoListFilter())
                val current = searches.searchPagingSource("latest", MemoSearchMode.Fuzzy, MemoListFilter())
                stale.load(PagingSource.LoadParams.Refresh(null, 10, false))
                    .shouldBeInstanceOf<PagingSource.LoadResult.Invalid<String, Memo>>()
                current.load(PagingSource.LoadParams.Prepend("", 10, false))
                    .shouldBeInstanceOf<PagingSource.LoadResult.Error<String, Memo>>()
            }
        }

        test("exact tags exclude child notes while subtree browsing includes both") {
            workspaceTest { root ->
                openLibrary(root)
                val top = saveNote("meeting #work")
                val child = saveNote("planning #work/project")
                saveNote("unrelated #workshop")
                val search = get<MemoSearchRepository>()
                suspend fun visible(mode: TagSelectionMode) = search
                    .getMemosByTagPagingSource(TagSelection(TagPath("work"), mode))
                    .loadPage(20)
                    .map { it.id }

                visible(TagSelectionMode.Exact) shouldBe listOf(top.id)
                val tags = MemoSearchUseCase(search)
                tags.tagSubtree(
                    "work",
                ).loadPage(20).map { it.id } shouldContainExactlyInAnyOrder listOf(child.id, top.id)
                shouldThrow<IllegalArgumentException> { tags.tagSubtree("work//project") }
            }
        }
    }
}

internal suspend fun <T : Any> PagingSource<String, T>.page(
    request: PagingSource.LoadParams<String>,
): PagingSource.LoadResult.Page<String, T> = when (val result = load(request)) {
    is PagingSource.LoadResult.Page -> result
    is PagingSource.LoadResult.Error -> throw result.throwable
    is PagingSource.LoadResult.Invalid -> error("Unexpectedly invalid page")
}
