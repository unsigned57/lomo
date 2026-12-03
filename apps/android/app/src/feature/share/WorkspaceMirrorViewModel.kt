package com.lomo.app.feature.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lomo.app.feature.common.appWhileSubscribed
import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.WorkspaceMirrorStatus
import com.lomo.domain.usecase.WorkspaceMirrorUseCase
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

internal data class WorkspaceMirrorUiState(
    val enabled: Boolean,
    val devices: ImmutableList<DiscoveredDevice>,
    val status: WorkspaceMirrorStatus,
)

internal class WorkspaceMirrorViewModel(
    private val lan: LanShareUiCoordinator,
    private val mirror: WorkspaceMirrorUseCase,
) : ViewModel() {
    val uiState: StateFlow<WorkspaceMirrorUiState> = combine(
        lan.lanShareEnabled,
        lan.discoveredDevices,
        mirror.status,
    ) {
            enabled,
            devices,
            status,
        ->
        WorkspaceMirrorUiState(enabled, devices.toImmutableList(), status)
    }.stateIn(
        viewModelScope,
        appWhileSubscribed(),
        WorkspaceMirrorUiState(false, persistentListOf(), WorkspaceMirrorStatus.Idle),
    )

    fun onNetworkPermissionGranted() = lan.refreshNetworkPermissionState()

    fun pair(device: DiscoveredDevice) = mirror.pair(device)

    fun receive(device: DiscoveredDevice) = mirror.receive(device)

    fun send(device: DiscoveredDevice) = mirror.send(device)

    fun cancelReceive() = mirror.cancelReceive()

    override fun onCleared() {
        lan.stopDiscovery()
    }
}
