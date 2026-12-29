package com.lomo.app.feature.search

import com.lomo.app.feature.memo.MemoMenuPresentationState
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSearchMode
import kotlinx.collections.immutable.ImmutableList

internal data class SearchScreenUiSnapshot(
    val query: String,
    val activeQuery: String,
    val searchMode: MemoSearchMode,
    val showLoading: Boolean,
    val searchFilter: MemoListFilter,
    val menuPreferences: MemoMenuPresentationState,
    val doubleTapEditEnabled: Boolean,
    val freeTextCopyEnabled: Boolean,
    val inputToolbarToolOrder: ImmutableList<String>,
    val rootDirectory: String?,
    val imageDirectory: String?,
    val imageMap: MediaLocations,
    val errorMessage: String?,
)
