package com.lomo.app.testing

import com.lomo.app.feature.search.SearchViewModel
import com.lomo.domain.repository.MemoSearchRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope

/** Exercise the actions bound to the screen and collect the same paged rows as the UI. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SearchDriver(
    scope: TestScope,
    private val dispatcher: TestDispatcher,
    fixture: MemoCollectionFixture,
    results: MemoSearchRepository,
) {
    private val application = fixture.start(scope, dispatcher) {
        single<MemoSearchRepository> { results }
    }
    private val model = scope.screen { application.get<SearchViewModel>() }
    private val list = scope.present(model.pagedUiMemos, dispatcher)
    private val actions get() = model.screenCommands

    init {
        scope.collectWhileSubscribed(model.uiState)
    }

    val loading get() = model.uiState.value.isSearching
    val error get() = model.collection.actions.errorMessage.value

    fun dismissError() = model.collection.actions.clearError()
    fun type(text: String) = actions.onQueryChanged(text)
    fun enter(text: String) {
        type(text)
        settle()
    }

    fun settle() {
        dispatcher.scheduler.runCurrent()
        dispatcher.scheduler.advanceUntilIdle()
        dispatcher.scheduler.runCurrent()
    }

    fun rows(): List<String> = list.snapshot().items.map { it.processedContent }

    fun scrollThroughResults(): List<String> = buildList {
        while (size < list.size) {
            add(checkNotNull(list[size]).processedContent)
            settle()
        }
    }
}
