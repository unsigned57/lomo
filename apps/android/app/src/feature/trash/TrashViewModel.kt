package com.lomo.app.feature.trash

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.lomo.app.feature.common.AppConfigStateProvider
import com.lomo.app.feature.common.MemoCollectionActions
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.app.feature.common.memoPages
import com.lomo.app.feature.common.newMemoOperationId
import com.lomo.app.feature.main.MemoUiMapper
import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.feature.main.mapPage
import com.lomo.app.feature.main.memoMedia
import com.lomo.app.provider.MediaResolver
import com.lomo.domain.model.EngineDiagnosticsRecorder
import com.lomo.domain.model.Memo
import com.lomo.domain.usecase.MemoTrashUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class TrashViewModel(
    diagnostics: EngineDiagnosticsRecorder,
    private val memoTrashUseCase: MemoTrashUseCase,
    appConfigStateProvider: AppConfigStateProvider,
    imageMapProvider: MediaResolver,
    memoUiMapper: MemoUiMapper,
) : ViewModel() {
    sealed interface TrashScreenState {
        data object Loading : TrashScreenState
        data object Ready : TrashScreenState
    }

    private val authority = appConfigStateProvider.admittedAuthority
    val uiState: StateFlow<TrashScreenState> = authority
        .map { if (it == null) TrashScreenState.Loading else TrashScreenState.Ready }
        .stateIn(viewModelScope, appWhileSubscribed(), TrashScreenState.Loading)

    private val media = memoMedia(
        appConfigStateProvider.rootDirectory,
        appConfigStateProvider.imageDirectory,
        imageMapProvider.imageMap,
    )
    private val deleted = authority.memoPages(viewModelScope) { memoTrashUseCase.getDeletedMemosPagingSource() }
    val pagedUiMemos: Flow<PagingData<MemoUiModel>> =
        combine(media, deleted, memoUiMapper::mapPage).cachedIn(viewModelScope)

    private val actions = MemoCollectionActions(diagnostics, viewModelScope) { memo ->
        memoUiMapper.mapToUiModel(
            memo,
            appConfigStateProvider.rootDirectory.value,
            appConfigStateProvider.imageDirectory.value,
            imageMapProvider.imageMap.value,
        )
    }
    val appPreferences = appConfigStateProvider.appPreferences
    val errorMessage = actions.errorMessage
    val deletingMemoIds = actions.deletingMemoIds
    val exitAnimationRegistry = actions.exitAnimationRegistry

    fun restoreMemo(memo: Memo, anchoredAfterKey: String?, onCommitted: (Memo) -> Unit = {}) =
        actions.removeRow(memo, anchoredAfterKey, "Failed to restore memo", onCommitted, memoTrashUseCase::restoreMemo)

    fun deletePermanently(memo: Memo, anchoredAfterKey: String?) = actions.removeRow(
        memo,
        anchoredAfterKey,
        "Failed to delete memo",
        mutation = memoTrashUseCase::deletePermanently,
    )

    fun clearTrash() {
        val operationId = newMemoOperationId()
        actions.launchMutation("Failed to clear trash") { memoTrashUseCase.clearTrash(operationId) }
    }

    fun clearError() = actions.clearError()
}
