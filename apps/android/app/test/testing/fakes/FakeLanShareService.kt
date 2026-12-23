package com.lomo.app.testing.fakes

import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.LanIncomingBatch
import com.lomo.domain.model.LanPairingRequest
import com.lomo.domain.model.LanShareRuntimeState
import com.lomo.domain.model.LanShareStartupFailure
import com.lomo.domain.model.LanTrustedPeer
import com.lomo.domain.model.ShareTransferState
import com.lomo.domain.repository.LanShareService
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

class FakeLanShareService : LanShareService {
    override val discoveredDevices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    override val pendingPairing = MutableStateFlow<LanPairingRequest?>(null)
    override val incomingBatches = MutableStateFlow<List<LanIncomingBatch>>(emptyList())
    override val trustedPeers = MutableStateFlow<List<LanTrustedPeer>>(emptyList())
    override val transferState = MutableStateFlow<ShareTransferState>(ShareTransferState.Idle)
    override val lanShareRuntimeState = MutableStateFlow(LanShareRuntimeState.Stopped)
    override val lanShareStartupFailures = MutableSharedFlow<LanShareStartupFailure>(extraBufferCapacity = 1)

    override val lanShareEnabled = MutableStateFlow(true)
    override val lanShareDeviceName = MutableStateFlow("Local")

    var servicesRunning = false
        private set
    val confirmedPairings = mutableListOf<String>()
    val declinedPairings = mutableListOf<String>()
    val approvedBatches = mutableListOf<Pair<String, String>>()
    val rejectedBatches = mutableListOf<Pair<String, String>>()
    val revokedPeers = mutableListOf<String>()
    val sentMemos = mutableListOf<SentMemo>()

    var sendMemoResult: Result<Unit> = Result.success(Unit)
    var setLanShareDeviceNameError: Throwable? = null
    var resetTransferStateError: Throwable? = null

    data class SentMemo(val device: DiscoveredDevice, val content: String, val timestamp: Long)

    override fun startServices() {
        servicesRunning = true
    }

    override fun stopServices() {
        servicesRunning = false
    }

    override suspend fun sendMemo(device: DiscoveredDevice, content: String, timestamp: Long): Result<Unit> {
        sentMemos += SentMemo(device, content, timestamp)
        return sendMemoResult
    }

    override fun confirmPairing(pairingId: String) {
        confirmedPairings += pairingId
    }

    override fun declinePairing(pairingId: String) {
        declinedPairings += pairingId
    }

    override fun approveIncoming(sessionId: String, batchId: String) {
        approvedBatches += sessionId to batchId
    }

    override fun rejectIncoming(sessionId: String, batchId: String) {
        rejectedBatches += sessionId to batchId
    }

    override fun revokePeer(deviceId: String) {
        revokedPeers += deviceId
    }

    override fun resetTransferState() {
        resetTransferStateError?.let { throw it }
        transferState.value = ShareTransferState.Idle
    }

    override suspend fun setLanShareEnabled(enabled: Boolean) {
        lanShareEnabled.value = enabled
    }

    override suspend fun setLanShareDeviceName(deviceName: String) {
        setLanShareDeviceNameError?.let { throw it }
        lanShareDeviceName.value = deviceName
    }
}
