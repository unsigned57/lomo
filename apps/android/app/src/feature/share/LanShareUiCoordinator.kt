package com.lomo.app.feature.share

import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.LanShareRuntimeState
import com.lomo.domain.model.LanShareStartupFailure
import com.lomo.domain.repository.LanShareService
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class LanDiscoveryUiState(
    val enabled: Boolean = false,
    val permission: LanSharePermissionState = LanSharePermissionState.Unrequested,
    val devices: ImmutableList<DiscoveredDevice> = persistentListOf(),
    val error: LanShareStartupFailure? = null,
)

/** Each screen owns its permission result. Only authorized subscribers keep device discovery running. */
class LanShareUiCoordinator(private val service: LanShareService) {
    private val permission = MutableStateFlow<LanSharePermissionState>(LanSharePermissionState.Unrequested)
    private val failure = MutableStateFlow<LanShareStartupFailure?>(null)
    val transferState = service.transferState
    val deviceName = service.lanShareDeviceName

    fun granted() {
        failure.value = null
        permission.value = LanSharePermissionState.Granted
    }

    fun denied() {
        permission.value = LanSharePermissionState.Denied
        failure.value = null
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun discovery(scope: CoroutineScope): Flow<LanDiscoveryUiState> {
        scope.launch {
            service.lanShareRuntimeState.collect { runtime ->
                when (runtime) {
                    LanShareRuntimeState.PermissionBlocked -> denied()

                    LanShareRuntimeState.Running, LanShareRuntimeState.WaitingForTopology -> {
                        if (permission.value == LanSharePermissionState.Denied) granted()
                    }

                    LanShareRuntimeState.Stopped -> Unit
                }
            }
        }
        scope.launch {
            service.lanShareStartupFailures.collect { failure.value = it }
        }
        val access = combine(service.lanShareEnabled, permission, failure) { enabled, permission, failure ->
            LanDiscoveryUiState(enabled = enabled, permission = permission, error = failure)
        }
        return access.flatMapLatest { current ->
            if (!current.enabled || current.permission != LanSharePermissionState.Granted || current.error != null) {
                flowOf(current)
            } else {
                service.discoveredDevices.map { current.copy(devices = it.toImmutableList()) }
            }
        }
    }

    suspend fun enabled(): Boolean = service.lanShareEnabled.first()

    suspend fun send(device: DiscoveredDevice, content: String, timestamp: Long) =
        service.sendMemo(device, content, timestamp).getOrThrow()

    suspend fun rename(name: String) = service.setLanShareDeviceName(name)

    fun resetTransfer() = service.resetTransferState()
}
