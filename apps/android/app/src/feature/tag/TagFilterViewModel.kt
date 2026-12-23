package com.lomo.app.feature.tag

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.lomo.app.feature.common.EditableMemoCollection
import com.lomo.app.feature.common.EditableMemoCollectionDependencies
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.memoPages
import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.feature.main.mapPage
import com.lomo.domain.usecase.MemoSearchUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class TagFilterScreenState(val tagName: String, val errorMessage: String? = null)

class TagFilterViewModel(
    dependencies: EditableMemoCollectionDependencies,
    search: MemoSearchUseCase,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val tagName = checkNotNull(savedStateHandle.get<String>("tagName")?.takeIf(String::isNotBlank)) {
        "TagFilterViewModel requires non-blank tagName route argument"
    }
    internal val collection = EditableMemoCollection(dependencies, viewModelScope)
    val uiState: StateFlow<TagFilterScreenState> = collection.actions.errorMessage
        .map { TagFilterScreenState(tagName, it) }
        .stateIn(viewModelScope, appWhileSubscribed(), TagFilterScreenState(tagName))

    private val results = dependencies.appConfigStateProvider.admittedAuthority.memoPages(viewModelScope) {
        search.tagSubtree(tagName)
    }
    val pagedUiMemos: Flow<PagingData<MemoUiModel>> =
        combine(collection.media, results, dependencies.memoUiMapper::mapPage).cachedIn(viewModelScope)
}
