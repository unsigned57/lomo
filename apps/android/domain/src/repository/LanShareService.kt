package com.lomo.domain.repository

import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.LanIncomingBatch
import com.lomo.domain.model.LanPairingRequest
import com.lomo.domain.model.LanShareRuntimeState
import com.lomo.domain.model.LanShareStartupFailure
import com.lomo.domain.model.LanTrustedPeer
import com.lomo.domain.model.ShareTransferState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Domain interface for LAN share operations: device discovery, memo transfer, and configuration.
 */
interface LanShareService {
    /** Collect only with permission. The first subscriber starts discovery and the last one releases it. */
    val discoveredDevices: Flow<List<DiscoveredDevice>>
    val pendingPairing: StateFlow<LanPairingRequest?>

    /** Every active inbound batch; nothing hides behind a first-item selection. */
    val incomingBatches: StateFlow<List<LanIncomingBatch>>
    val trustedPeers: StateFlow<List<LanTrustedPeer>>
    val transferState: StateFlow<ShareTransferState>
    val lanShareRuntimeState: StateFlow<LanShareRuntimeState>
    val lanShareStartupFailures: Flow<LanShareStartupFailure>
    val lanShareEnabled: Flow<Boolean>
    val lanShareDeviceName: Flow<String>

    fun startServices()

    fun stopServices()

    suspend fun sendMemo(device: DiscoveredDevice, content: String, timestamp: Long): Result<Unit>

    fun confirmPairing(pairingId: String)

    fun declinePairing(pairingId: String)

    fun approveIncoming(sessionId: String, batchId: String)

    fun rejectIncoming(sessionId: String, batchId: String)

    fun revokePeer(deviceId: String)

    fun resetTransferState()

    suspend fun setLanShareEnabled(enabled: Boolean)

    suspend fun setLanShareDeviceName(deviceName: String)
}
