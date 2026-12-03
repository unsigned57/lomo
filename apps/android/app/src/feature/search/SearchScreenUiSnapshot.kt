package com.lomo.app.feature.search

import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.MemoListFilter
import com.lomo.domain.model.MemoSearchMode
import kotlinx.collections.immutable.ImmutableList

internal data class SearchScreenUiSnapshot(
    val query: String,
    val searchMode: MemoSearchMode,
    val showLoading: Boolean,
    val searchFilter: MemoListFilter,
    val shareCardShowTime: Boolean,
    val shareCardShowSignature: Boolean,
    val shareCardSignatureText: String,
    val customFontPath: String?,
    val doubleTapEditEnabled: Boolean,
    val freeTextCopyEnabled: Boolean,
    val inputToolbarToolOrder: ImmutableList<String>,
    val rootDirectory: String?,
    val imageDirectory: String?,
    val imageMap: MediaLocations,
    val errorMessage: String?,
)
