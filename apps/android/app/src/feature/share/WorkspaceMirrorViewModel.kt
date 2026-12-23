package com.lomo.app.feature.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.domain.model.WorkspaceMirrorStatus
import com.lomo.domain.usecase.WorkspaceMirrorUseCase
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

internal data class WorkspaceMirrorUiState(
    val discovery: LanDiscoveryUiState = LanDiscoveryUiState(),
    val status: WorkspaceMirrorStatus = WorkspaceMirrorStatus.Idle,
)

internal class WorkspaceMirrorViewModel(val lan: LanShareUiCoordinator, val mirror: WorkspaceMirrorUseCase) :
    ViewModel() {
    val uiState: StateFlow<WorkspaceMirrorUiState> = combine(
        lan.discovery(viewModelScope),
        mirror.status,
        ::WorkspaceMirrorUiState,
    ).stateIn(viewModelScope, appWhileSubscribed(), WorkspaceMirrorUiState())
}
