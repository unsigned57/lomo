package com.lomo.domain.repository

import com.lomo.domain.model.DiscoveredDevice
import com.lomo.domain.model.WorkspaceMirrorStatus
import kotlinx.coroutines.flow.StateFlow

interface WorkspaceMirrorService {
    val workspaceMirrorStatus: StateFlow<WorkspaceMirrorStatus>

    fun pairWorkspacePeer(device: DiscoveredDevice)

    fun receiveWorkspaceFrom(device: DiscoveredDevice)

    fun sendWorkspaceTo(device: DiscoveredDevice)

    fun cancelWorkspaceReceive()
}
